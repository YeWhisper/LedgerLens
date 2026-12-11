package cn.ledgerlens.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 保存流程租约、节点检查点和待办进度，支持中断后从已完成节点继续。
 * 每次数据库更新仅占用一个短事务。模型调用期间不持有数据库连接或数据库锁。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Repository
public class FlowStore {
    final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher bus;

    FlowStore(JdbcTemplate db, ObjectMapper json, TransactionTemplate tx, ApplicationEventPublisher bus) {
        this.db = db;
        this.json = json;
        this.tx = tx;
        this.bus = bus;
    }

    static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "FLOW_NOT_FOUND");
    }

    static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    Lease acquire(Context c, Plan supplied) {
        return tx.execute(s -> {
            db.update("""
                INSERT INTO flow_instance(id,tenant,owner_id,question,plan,status) VALUES(?,?,?,?,?::jsonb,'READY')
                ON CONFLICT(id) DO NOTHING
                """, c.runId(), c.tenant(), c.user(), c.question(), write(supplied));
            var rows = db.query("""
                SELECT *,(lease_until>clock_timestamp()) AS live FROM flow_instance
                WHERE id=? AND tenant=? AND owner_id=? FOR UPDATE
                """, (rs, n) -> {
                if (!c.question().equals(rs.getString("question"))) {
                    throw conflict("FLOW_INPUT_CHANGED");
                }
                Plan pinned = read(rs.getString("plan"), Plan.class);
                return switch (rs.getString("status")) {
                    case "SUCCEEDED" -> new Lease(null, pinned, read(rs.getString("result"), Result.class));
                    case "PAUSED" -> new Lease(null, pinned, new Result("PAUSED", "", Map.of()));
                    case "RUNNING" -> {
                        if (rs.getBoolean("live")) {
                            throw conflict("FLOW_BUSY");
                        }
                        yield new Lease(UUID.randomUUID(), pinned, null);
                    }
                    default -> new Lease(UUID.randomUUID(), pinned, null);
                };
            }, c.runId(), c.tenant(), c.user());
            if (rows.isEmpty()) {
                throw notFound();
            }
            var lease = rows.get(0);
            if (lease.token() != null) {
                db.update(
                    "UPDATE flow_instance SET token=?,lease_until=clock_timestamp()+interval '45 seconds',status='RUNNING' WHERE id=?",
                    lease.token(), c.runId());
                event(c, "RUN_STARTED", "", lease.plan().strategy().name());
            }
            return lease;
        });
    }

    boolean heartbeat(Context c, UUID token) {
        return db.update("""
            UPDATE flow_instance SET lease_until=clock_timestamp()+interval '45 seconds'
            WHERE id=? AND token=? AND status='RUNNING' AND lease_until>clock_timestamp()
            """, c.runId(), token) == 1;
    }

    private void fenced(Context c, UUID token) {
        var rows =
            db.query("SELECT status,token,lease_until>clock_timestamp() FROM flow_instance WHERE id=? FOR UPDATE",
                (rs, n) -> {
                    if ("PAUSED".equals(rs.getString(1))) {
                        throw new Paused();
                    }
                    if (!token.equals(rs.getObject(2)) || !rs.getBoolean(3)) {
                        throw new Lost();
                    }
                    return true;
                }, c.runId());
        if (rows.isEmpty()) {
            throw new Lost();
        }
    }

    void startStep(Context c, UUID token, String step, int order, List<Node> nodes) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            int started = db.update("""
                INSERT INTO flow_step(run_id,name,ordinal,status) VALUES(?,?,?,'IN_PROGRESS')
                ON CONFLICT(run_id,name) DO UPDATE SET status='IN_PROGRESS'
                WHERE flow_step.status IN ('TODO','FAILED')
                """, c.runId(), step, order);
            for (Node n : nodes) {
                db.update("""
                    INSERT INTO flow_checkpoint(run_id,step,node,agent,status) VALUES(?,?,?,?,'TODO') ON CONFLICT DO NOTHING
                    """, c.runId(), step, n.id(), n.agent());
            }
            if (started != 0) {
                event(c, "STEP_STARTED", step, "");
            }
        });
    }

    Reply beginNode(Context c, UUID token, String step, Node node) {
        return tx.execute(s -> {
            fenced(c, token);
            String cached =
                db.queryForObject("SELECT reply::text FROM flow_checkpoint WHERE run_id=? AND step=? AND node=?",
                    String.class, c.runId(), step, node.id());
            if (cached != null) {
                return read(cached, Reply.class);
            }
            db.update("""
                UPDATE flow_checkpoint SET status='IN_PROGRESS',attempts=attempts+1,todo_ordinal=COALESCE(todo_ordinal,
                (SELECT ordinal FROM flow_todo WHERE run_id=? AND status='IN_PROGRESS')) WHERE run_id=? AND step=? AND node=?
                """, c.runId(), c.runId(), step, node.id());
            event(c, "CHECKPOINT_STARTED", node.id(), step);
            return null;
        });
    }

    void endNode(Context c, UUID token, String step, Node node, Reply reply) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            db.update("UPDATE flow_checkpoint SET status='DONE',reply=?::jsonb WHERE run_id=? AND step=? AND node=?",
                write(reply), c.runId(), step, node.id());
            event(c, "CHECKPOINT_FINISHED", node.id(), step);
        });
    }

    void endStep(Context c, UUID token, String step) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            if (db.update("UPDATE flow_step SET status='DONE' WHERE run_id=? AND name=? AND status='IN_PROGRESS'",
                c.runId(), step) > 0) {
                event(c, "STEP_FINISHED", step, "");
            }
        });
    }

    void finish(Context c, UUID token, Result result) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            db.update(
                "UPDATE flow_instance SET status='SUCCEEDED',token=NULL,lease_until=NULL,result=?::jsonb WHERE id=?",
                write(result), c.runId());
            event(c, "RUN_FINISHED", "", result.status());
        });
    }

    void failed(Context c, UUID token) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            db.update("UPDATE flow_instance SET status='RETRYABLE',token=NULL,lease_until=NULL WHERE id=?", c.runId());
            db.update("UPDATE flow_step SET status='FAILED' WHERE run_id=? AND status='IN_PROGRESS'", c.runId());
            db.update("UPDATE flow_checkpoint SET status='FAILED' WHERE run_id=? AND status='IN_PROGRESS'", c.runId());
            event(c, "FAILED", "", "RETRYABLE");
        });
    }

    public List<Map<String, Object>> events(UUID id, String tenant, String user, long after) {
        access(id, tenant, user);
        return db.queryForList(
            "SELECT seq,kind,node,detail,at FROM flow_event WHERE run_id=? AND seq>? ORDER BY seq LIMIT 200", id,
            after);
    }

    public Map<String, Object> view(UUID id, String tenant, String user) {
        var item = access(id, tenant, user);
        var response = new LinkedHashMap<String, Object>(item);
        response.put("steps",
            db.queryForList("SELECT name,ordinal,status FROM flow_step WHERE run_id=? ORDER BY ordinal", id));
        response.put("subSteps", db.queryForList("""
            SELECT step,node,agent,status,attempts,todo_ordinal FROM flow_checkpoint WHERE run_id=? ORDER BY step,node
            """, id));
        response.put("todoList", todos(id));
        return response;
    }

    private Map<String, Object> access(UUID id, String tenant, String user) {
        return db.queryForList("SELECT id,status FROM flow_instance WHERE id=? AND tenant=? AND owner_id=?", id, tenant,
            user).stream().findFirst().orElseThrow(FlowStore::notFound);
    }

    public void control(UUID id, String tenant, String user, boolean resume) {
        tx.executeWithoutResult(s -> {
            List<Context> contexts = db.query("""
                SELECT question FROM flow_instance WHERE id=? AND tenant=? AND owner_id=? FOR UPDATE
                """, (rs, n) -> new Context(id, tenant, user, rs.getString(1)), id, tenant, user);
            if (contexts.isEmpty()) {
                throw notFound();
            }
            String before = db.queryForObject("SELECT status FROM flow_instance WHERE id=?", String.class, id);
            String after = resume ? "READY" : "PAUSED";
            if (after.equals(before)) {
                return;
            }
            if (resume ? !"PAUSED".equals(before) : "SUCCEEDED".equals(before)) {
                throw conflict("FLOW_STATE_CONFLICT");
            }
            // 清除 token 后，暂停前的慢调用即使较晚返回，也无法覆盖恢复后写入的结果。
            db.update("UPDATE flow_instance SET status=?,token=NULL,lease_until=NULL WHERE id=?", after, id);
            // 子流程也有自己的租约。暂停时撤销子租约，已经完成的节点仍然命中检查点。
            db.update("""
                UPDATE flow_instance SET status=?,token=NULL,lease_until=NULL
                WHERE id IN (SELECT child_id FROM gw_mount WHERE run_id=?) AND status IN (?,?)
                """, after, id, resume ? "PAUSED" : "RUNNING", resume ? "PAUSED" : "RETRYABLE");
            event(contexts.get(0), resume ? "RESUMED" : "PAUSED", "", "");
        });
    }

    List<Map<String, Object>> todos(UUID run) {
        return db.queryForList("SELECT ordinal,title,status FROM flow_todo WHERE run_id=? ORDER BY ordinal", run);
    }

    List<Map<String, Object>> changeTodo(Context c, UUID token, String step, String node, String action, int ordinal,
        List<String> titles) {
        return tx.execute(s -> {
            fenced(c, token);
            var list = todos(c.runId());
            if ("init".equals(action) || "append".equals(action)) {
                if ("init".equals(action) && !list.isEmpty()) {
                    if (!list.stream().map(t -> t.get("title")).toList().equals(titles)) {
                        throw conflict("TODO_ALREADY_INITIALIZED");
                    }
                    return list;
                }
                if (titles == null || titles.isEmpty() || list.size() + titles.size() > 48) {
                    throw conflict("TODO_SIZE");
                }
                int order = list.size();
                for (String title : titles) {
                    if (title == null || title.isBlank() || title.length() > 300) {
                        throw conflict("TODO_TITLE");
                    }
                    db.update("INSERT INTO flow_todo(run_id,ordinal,title,status) VALUES(?,?,?,'TODO')", c.runId(),
                        ++order, title);
                }
            } else {
                String next = switch (action) {
                    case "finish" -> "DONE";
                    case "skip" -> "SKIPPED";
                    case "fail" -> "FAILED";
                    default -> throw conflict("TODO_ACTION");
                };
                if (db.update("UPDATE flow_todo SET status=? WHERE run_id=? AND ordinal=? AND status='IN_PROGRESS'",
                    next, c.runId(), ordinal) != 1) {
                    throw conflict("TODO_NOT_ACTIVE");
                }
            }
            db.update("""
                UPDATE flow_todo SET status='IN_PROGRESS' WHERE run_id=? AND ordinal=(
                SELECT min(ordinal) FROM flow_todo WHERE run_id=? AND status='TODO')
                AND NOT EXISTS(SELECT 1 FROM flow_todo WHERE run_id=? AND status='IN_PROGRESS')
                """, c.runId(), c.runId(), c.runId());
            db.update("""
                UPDATE flow_checkpoint SET todo_ordinal=(SELECT ordinal FROM flow_todo WHERE run_id=? AND status='IN_PROGRESS')
                WHERE run_id=? AND step=? AND node=? AND todo_ordinal IS NULL
                """, c.runId(), c.runId(), step, node);
            event(c, "TODO_CHANGED", node, action + " " + ordinal);
            return todos(c.runId());
        });
    }

    private void event(Context c, String kind, String node, String detail) {
        db.update("INSERT INTO flow_event(run_id,kind,node,detail) VALUES(?,?,?,?)", c.runId(), kind, node, detail);
        bus.publishEvent(new Signal(c.runId(), c.tenant(), c.user(), kind, node, detail));
    }

    String write(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid flow JSON", e);
        }
    }

    <T> T read(String v, Class<T> type) {
        try {
            return json.readValue(v, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid persisted flow", e);
        }
    }

    /**
     * 领取流程后的凭据，包含写回所需的令牌、固定的计划和可回放的结果。
     */
    record Lease(UUID token, Plan plan, Result cached) {
    }

    /**
     * 表示当前执行者已失去租约，后续结果不能再写入该流程。
     */
    static final class Lost extends RuntimeException {
    }

    /**
     * 通知执行器当前流程已暂停，停止推进后续步骤。
     */
    static final class Paused extends RuntimeException {
    }
}
