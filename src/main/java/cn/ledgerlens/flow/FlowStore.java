package cn.ledgerlens.flow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    final FlowMapper mapper;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher bus;

    FlowStore(FlowMapper mapper, ObjectMapper json, TransactionTemplate tx, ApplicationEventPublisher bus) {
        this.mapper = mapper;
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
            mapper.createInstance(c.runId(), c.tenant(), c.user(), c.question(), write(supplied));
            var row = mapper.lockInstance(c.runId(), c.tenant(), c.user());
            if (row == null) {
                throw notFound();
            }
            if (!c.question().equals(row.question())) {
                throw conflict("FLOW_INPUT_CHANGED");
            }
            Plan pinned = read(row.plan(), Plan.class);
            var lease = switch (row.status()) {
                case "SUCCEEDED" -> new Lease(null, pinned, read(row.result(), Result.class));
                case "PAUSED" -> new Lease(null, pinned, new Result("PAUSED", "", Map.of()));
                case "RUNNING" -> {
                    if (row.live()) {
                        throw new LeaseConflict("FLOW_BUSY", null);
                    }
                    yield new Lease(UUID.randomUUID(), pinned, null);
                }
                default -> new Lease(UUID.randomUUID(), pinned, null);
            };
            if (lease.token() != null) {
                if (c.parentLease() != null && !c.parentLease().check(false)) {
                    throw new LeaseConflict("FLOW_LEASE_LOST", null);
                }
                mapper.acquire(lease.token(), c.runId());
                event(c, "RUN_STARTED", "", lease.plan().strategy().name());
            }
            return lease;
        });
    }

    boolean heartbeat(Context c, UUID token) {
        return tx.execute(s -> {
            // 与检查点、暂停保持同一锁序。网关已失效时不能只续流程，阻塞后续接管。
            if (mapper.heartbeat(c.runId(), token) != 1) {
                return false;
            }
            if (c.parentLease() != null && !c.parentLease().check(true)) {
                s.setRollbackOnly();
                return false;
            }
            return true;
        });
    }

    void beforeTool(Context c, UUID token) {
        tx.executeWithoutResult(s -> fenced(c, token));
    }

    private void fenced(Context c, UUID token) {
        var row = mapper.lockLease(c.runId());
        if (row != null && "PAUSED".equals(row.status())) {
            throw new Paused();
        }
        if (row == null || !token.equals(row.token()) || !row.live()
            || (c.parentLease() != null && !c.parentLease().check(false))) {
            throw new Lost();
        }
    }

    void startStep(Context c, UUID token, String step, int order, List<Node> nodes) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            int started = mapper.startStep(c.runId(), step, order);
            for (Node n : nodes) {
                mapper.createCheckpoint(c.runId(), step, n.id(), n.agent());
            }
            if (started != 0) {
                event(c, "STEP_STARTED", step, "");
            }
        });
    }

    Reply beginNode(Context c, UUID token, String step, Node node) {
        return tx.execute(s -> {
            fenced(c, token);
            String cached = mapper.cachedReply(c.runId(), step, node.id());
            if (cached != null) {
                return read(cached, Reply.class);
            }
            mapper.beginNode(c.runId(), step, node.id());
            event(c, "CHECKPOINT_STARTED", node.id(), step);
            return null;
        });
    }

    void endNode(Context c, UUID token, String step, Node node, Reply reply) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            mapper.completeNode(write(reply), c.runId(), step, node.id());
            event(c, "CHECKPOINT_FINISHED", node.id(), step);
        });
    }

    void endStep(Context c, UUID token, String step) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            if (mapper.completeStep(c.runId(), step) > 0) {
                event(c, "STEP_FINISHED", step, "");
            }
        });
    }

    void finish(Context c, UUID token, Result result) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            mapper.succeed(write(result), c.runId());
            event(c, "RUN_FINISHED", "", result.status());
        });
    }

    void failed(Context c, UUID token) {
        tx.executeWithoutResult(s -> {
            fenced(c, token);
            mapper.releaseForRetry(c.runId());
            mapper.failSteps(c.runId());
            mapper.failNodes(c.runId());
            event(c, "FAILED", "", "RETRYABLE");
        });
    }

    public List<Map<String, Object>> events(UUID id, String tenant, String user, long after) {
        access(id, tenant, user);
        return mapper.events(id, after);
    }

    public Map<String, Object> view(UUID id, String tenant, String user) {
        var item = access(id, tenant, user);
        var response = new LinkedHashMap<String, Object>(item);
        response.put("steps", mapper.steps(id));
        response.put("subSteps", mapper.checkpoints(id));
        response.put("todoList", todos(id));
        return response;
    }

    private Map<String, Object> access(UUID id, String tenant, String user) {
        return mapper.visibleInstance(id, tenant, user).orElseThrow(FlowStore::notFound);
    }

    public void control(UUID id, String tenant, String user, boolean resume) {
        control(id, tenant, user, resume, null);
    }

    /** 恢复时核对暂停来源，手动操作不能替代审批决定，旧审批也不能释放新的等待项。 */
    public void control(UUID id, String tenant, String user, boolean resume, UUID approvalId) {
        tx.executeWithoutResult(s -> {
            var row = mapper.lockControl(id, tenant, user);
            if (row == null) {
                throw notFound();
            }
            String before = row.status();
            String after = resume ? "READY" : "PAUSED";
            if (resume && !Objects.equals(approvalId, row.waitingApprovalId())) {
                throw conflict("FLOW_STATE_CONFLICT");
            }
            if (after.equals(before)) {
                return;
            }
            if (resume ? !"PAUSED".equals(before) : "SUCCEEDED".equals(before)) {
                throw conflict("FLOW_STATE_CONFLICT");
            }
            // 清除 token 后，暂停前的慢调用即使较晚返回，也无法覆盖恢复后写入的结果。
            mapper.changeStatus(after, id, resume ? null : approvalId);
            // 子流程也有自己的租约。暂停时撤销子租约，已经完成的节点仍然命中检查点。
            mapper.changeChildren(after, id, resume ? "PAUSED" : "RUNNING", resume ? "PAUSED" : "RETRYABLE");
            event(new Context(id, tenant, user, row.question()), resume ? "RESUMED" : "PAUSED", "", "");
        });
    }

    List<Map<String, Object>> todos(UUID run) {
        return mapper.todos(run);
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
                    mapper.addTodo(c.runId(), ++order, title);
                }
            } else {
                String next = switch (action) {
                    case "finish" -> "DONE";
                    case "skip" -> "SKIPPED";
                    case "fail" -> "FAILED";
                    default -> throw conflict("TODO_ACTION");
                };
                if (mapper.finishTodo(next, c.runId(), ordinal) != 1) {
                    throw conflict("TODO_NOT_ACTIVE");
                }
            }
            mapper.startNextTodo(c.runId());
            mapper.bindTodo(c.runId(), step, node);
            event(c, "TODO_CHANGED", node, action + " " + ordinal);
            return todos(c.runId());
        });
    }

    private void event(Context c, String kind, String node, String detail) {
        mapper.appendEvent(c.runId(), kind, node, detail);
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

    /** 流程被占用或执行权已转移，上层队列应退避，不消耗业务重试次数。 */
    public static final class LeaseConflict extends ResponseStatusException {
        LeaseConflict(String reason, Throwable cause) {
            super(HttpStatus.CONFLICT, reason, cause);
        }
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
