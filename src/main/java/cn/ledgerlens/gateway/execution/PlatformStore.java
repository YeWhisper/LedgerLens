package cn.ledgerlens.gateway.execution;

import cn.ledgerlens.RunObservation;
import cn.ledgerlens.documents.Documents;
import cn.ledgerlens.flow.FlowTypes.Node;
import cn.ledgerlens.flow.FlowTypes.Plan;
import cn.ledgerlens.flow.FlowTypes.Strategy;
import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.ops.policy.GatewayRules;
import cn.ledgerlens.research.PortfolioSnapshots;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.ThreadAccess;
import cn.ledgerlens.shared.InputPrivacy;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static cn.ledgerlens.gateway.execution.PlatformInput.Request;

/**
 * 持久化助手任务、租约和事件，使后台执行与浏览器连接可以独立恢复。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class PlatformStore {
    private final ThreadAccess threads;
    private final PortfolioSnapshots research;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final JsonCodec json;
    private final AssetRegistry assets;
    private final Documents docs;
    private final RunObservation observation;
    private final BizLogger logs;
    private final cn.ledgerlens.intelligence.connector.UserEntitlements entitlements;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    PlatformStore(ThreadAccess threads, PortfolioSnapshots research, JdbcTemplate db, ObjectMapper mapper,
        JsonCodec json, AssetRegistry assets, Documents docs, RunObservation observation, BizLogger logs,
        cn.ledgerlens.intelligence.connector.UserEntitlements entitlements,
        org.springframework.transaction.support.TransactionTemplate tx) {
        this.threads = threads;
        this.research = research;
        this.db = db;
        this.mapper = mapper;
        this.json = json;
        this.assets = assets;
        this.docs = docs;
        this.observation = observation;
        this.logs = logs;
        this.entitlements = entitlements;
        this.tx = tx;
    }

    static String sha(String s) {
        try {
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Ticket submit(Identity who, Request input) {
        UUID id = input.runId() == null ? UUID.randomUUID() : input.runId();
        String fingerprint = sha(json.write(input));
        var replay = replay(who, id, fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        Plan plan;
        if (input.workflow() == null) {
            plan =
                new Plan(Strategy.ONE_AGENT, List.of(new Node("answer", input.agent(), "回答本轮用户问题", List.of())),
                    1);
        } else {
            var spec =
                assets.active(who.tenant(), "WORKFLOW", input.workflow(), who.user()).orElseThrow(Problem::missing);
            plan = mapper.convertValue(spec, Plan.class);
        }
        checkAgents(who, plan);
        Plan mounted = null;
        if (plan.strategy() == Strategy.ONE_AGENT) {
            var ref = assets.active(who.tenant(), "AGENT", plan.nodes().get(0).agent(), who.user())
                .map(v -> v.path("mountedWorkflow").asText("")).orElse("");
            if (!ref.isBlank()) {
                var spec = assets.active(who.tenant(), "WORKFLOW", ref, who.user()).orElseThrow(Problem::missing);
                mounted = mapper.convertValue(spec, Plan.class);
                checkAgents(who, mounted);
            }
        }
        final Plan pinned = mounted;
        // 对外授权已完成，事务只对通过审核的计划快照做入队、配额和幂等检查。
        return tx.execute(t -> enqueue(who, input, id, fingerprint, plan, pinned));
    }

    private Optional<Ticket> replay(Identity who, UUID id, String fingerprint) {
        return db.query("SELECT thread_id,fingerprint FROM gw_run WHERE id=? AND tenant=? AND owner_id=?", (rs, n) -> {
            if (!fingerprint.equals(rs.getString(2))) {
                throw Problem.conflict("RUN_ID_REUSED");
            }
            return new Ticket(id, rs.getObject(1, UUID.class));
        }, id, who.tenant(), who.user()).stream().findFirst();
    }

    private Ticket enqueue(Identity who, Request input, UUID id, String fingerprint, Plan plan, Plan mounted) {
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?,31))", rs -> {
        }, who.tenant());
        var replay = replay(who, id, fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (db.queryForObject("SELECT count(*) FROM gw_run WHERE tenant=? AND state IN ('QUEUED','RUNNING','PAUSED')",
            Integer.class, who.tenant()) >= 100) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_QUEUE_FULL");
        }
        String question = InputPrivacy.redact(input.question(), 3000);
        String excerpts = docs.excerpts(who.tenant(), who.user(), input.documents(), question);
        if (input.snapshotId() != null) {
            research.read(who.tenant(), input.snapshotId());
        }
        var decision = GatewayRules.evaluate(
            assets.active(who.tenant(), "GATEWAY", "default", who.user()).orElseGet(mapper::createObjectNode),
            who.user(), question + "\n" + excerpts);
        logs.record(BizEvent.Layer.GATEWAY, "policy", decision.action(), Map.of("runId", id.toString()));
        if ("block".equalsIgnoreCase(decision.action())) {
            throw new Problem(HttpStatus.FORBIDDEN, "GATEWAY_POLICY_BLOCK");
        }
        UUID thread = input.threadId() == null ? UUID.randomUUID() : input.threadId();
        db.update("INSERT INTO gw_thread(id,tenant,owner_id,title) VALUES(?,?,?,?) ON CONFLICT DO NOTHING", thread,
            who.tenant(), who.user(), question.substring(0, Math.min(70, question.length())));
        threads.requireOwner(who, thread);
        if (db.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM gw_run WHERE thread_id=? AND state IN ('QUEUED','RUNNING','PAUSED'))",
            Boolean.class, thread)) {
            throw Problem.conflict("THREAD_HAS_ACTIVE_RUN");
        }
        var persisted =
            new Request(thread, id, question, input.workflow(), input.agent(), input.documents(), input.controls(),
                input.intentOverride(), input.snapshotId());
        var parent = observation.current();
        int count = db.update("""
                INSERT INTO gw_run(id,thread_id,tenant,owner_id,fingerprint,payload,scopes,plan,mounted_plan,state,parent_trace_id,parent_span_id,parent_sampled)
                VALUES(?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,'QUEUED',?,?,?) ON CONFLICT DO NOTHING
                """, id, thread, who.tenant(), who.user(), fingerprint, json.write(persisted), json.write(who.scopes()),
            json.write(plan), mounted == null ? null : json.write(mounted), parent.traceId(), parent.spanId(),
            parent.sampled());
        if (count == 0) {
            throw Problem.conflict("RUN_ID_UNAVAILABLE");
        }
        insert(id, "RUN_STARTED", Map.of("runId", id, "threadId", thread));
        insert(id, "MESSAGES_SNAPSHOT",
            Map.of("messages", List.of(Map.of("id", id + "-user", "role", "user", "content", question))));
        insert(id, "STATE_SNAPSHOT", Map.of("snapshot", Map.of("state", "QUEUED", "controls", input.controls())));
        if ("warn".equalsIgnoreCase(decision.action())) {
            insert(id, "CUSTOM", Map.of("name", "gateway_warning", "value", Map.of("score", decision.score())));
        }
        return new Ticket(id, thread);
    }

    private void checkAgents(Identity who, Plan plan) {
        var disabled = assets.disabled(who.tenant(), "AGENT");
        for (Node node : plan.nodes()) {
            entitlements.check(who.tenant(), who.user(), who.scopes(), node.agent());
            if (disabled.contains(node.agent())) {
                throw Problem.missing();
            }
            var access = assets.active(who.tenant(), "AGENT", node.agent(), who.user());
            if (access.isPresent()) {
                for (var scope : access.get().path("requiredScopes")) {
                    if (!who.scopes().contains(scope.asText())) {
                        throw new Problem(HttpStatus.FORBIDDEN, "AGENT_SCOPE_REQUIRED");
                    }
                }
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void linkChild(Job job, UUID child) {
        if (!owned(job)) {
            throw Problem.conflict("RUN_LEASE_LOST");
        }
        db.update("INSERT INTO gw_mount(child_id,run_id) VALUES (?,?) ON CONFLICT DO NOTHING", child, job.id());
    }

    public State state(Identity who, UUID id) {
        return db.query("SELECT thread_id,state,result FROM gw_run WHERE id=? AND tenant=? AND owner_id=?",
            (rs, n) -> new State(id, rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), id, who.tenant(),
            who.user()).stream().findFirst().orElseThrow(Problem::missing);
    }

    public List<Map<String, Object>> history(Identity who, UUID thread) {
        threads.requireOwner(who, thread);
        return db.queryForList("""
            SELECT id AS "runId",payload->>'question' AS question,result AS answer,state,created_at AS "createdAt"
            FROM gw_run WHERE thread_id=? AND tenant=? AND owner_id=? ORDER BY created_at DESC LIMIT 100
            """, thread, who.tenant(), who.user());
    }

    public List<Map<String, Object>> threads(Identity who) {
        return db.queryForList(
            "SELECT id,title,created_at FROM gw_thread WHERE tenant=? AND owner_id=? ORDER BY created_at DESC LIMIT 100",
            who.tenant(), who.user());
    }

    @Transactional(rollbackFor = Exception.class)
    public Optional<Job> claim() {
        // 用数据库时钟发放租约，SDK 推理发生在提交事务之后。长任务由独立的心跳续约。
        var tasks = db.query("""
            SELECT * FROM gw_run WHERE (state='QUEUED' AND available_at<=now()) OR (state='RUNNING' AND lease_until<=now())
            ORDER BY available_at,created_at LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (rs, n) -> new Job(rs.getObject("id", UUID.class), rs.getObject("thread_id", UUID.class),
            new Identity(rs.getString("tenant"), rs.getString("owner_id"),
                Set.of(json.read(rs.getString("scopes"), String[].class))),
            json.read(rs.getString("payload"), Request.class), json.read(rs.getString("plan"), Plan.class),
            rs.getString("mounted_plan") == null ? null : json.read(rs.getString("mounted_plan"), Plan.class),
            rs.getInt("attempt") + 1, rs.getInt("resume_epoch"),
            new RunObservation.Parent(rs.getString("parent_trace_id"), rs.getString("parent_span_id"),
                rs.getObject("parent_sampled", Boolean.class))));
        if (tasks.isEmpty()) {
            return Optional.empty();
        }
        Job job = tasks.get(0);
        if (job.attempt() > 3) {
            terminalFailure(job.id());
            return Optional.empty();
        }
        db.update("UPDATE gw_run SET state='RUNNING',attempt=?,lease_until=now()+interval '90 seconds' WHERE id=?",
            job.attempt(), job.id());
        insert(job.id(), "CUSTOM", Map.of("name", "execution_attempt", "value", job.attempt()));
        return Optional.of(job);
    }

    boolean renew(Job j) {
        return db.update("""
            UPDATE gw_run SET lease_until=now()+interval '90 seconds'
            WHERE id=? AND state='RUNNING' AND attempt=? AND resume_epoch=? AND lease_until>now()
            """, j.id(), j.attempt(), j.resumeEpoch()) == 1;
    }

    @Transactional(rollbackFor = Exception.class)
    public void emit(Job j, String type, Map<String, ?> payload) {
        if (owned(j)) {
            insert(j.id(), type, payload);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void finish(Job j, String status, String text) {
        if (!owned(j)) {
            return;
        }
        boolean paused = "PAUSED".equals(status);
        if (paused && db.queryForObject("SELECT EXISTS(SELECT 1 FROM flow_instance WHERE id=? AND status='READY')",
            Boolean.class, j.id())) {
            // 用户可能在旧 worker 把 PAUSED 写回网关之前就按了恢复。
            db.update("UPDATE gw_run SET state='QUEUED',attempt=0,available_at=now(),lease_until=NULL WHERE id=?",
                j.id());
            return;
        }
        db.update("UPDATE gw_run SET state=?,result=?,lease_until=NULL WHERE id=?", paused ? "PAUSED" : "DONE", text,
            j.id());
        insert(j.id(), "STATE_DELTA",
            Map.of("delta", List.of(Map.of("op", "replace", "path", "/state", "value", paused ? "PAUSED" : "DONE"))));
        if (!paused) {
            logs.record(BizEvent.Layer.PRESENTATION, "run.finish", "ok", Map.of("runId", j.id().toString()));
            String msg = j.id() + "-final";
            insert(j.id(), "TEXT_MESSAGE_START", Map.of("messageId", msg, "role", "assistant"));
            if (text != null && !text.isEmpty()) {
                insert(j.id(), "TEXT_MESSAGE_CONTENT", Map.of("messageId", msg, "delta", text));
            }
            insert(j.id(), "TEXT_MESSAGE_END", Map.of("messageId", msg));
            insert(j.id(), "RUN_FINISHED", Map.of("runId", j.id(), "threadId", j.thread()));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void retry(Job job) {
        if (!owned(job)) {
            return;
        }
        if (job.attempt() >= 3) {
            terminalFailure(job.id());
            return;
        }
        db.update(
            "UPDATE gw_run SET state='QUEUED',lease_until=NULL,available_at=now()+interval '3 seconds' WHERE id=?",
            job.id());
        insert(job.id(), "CUSTOM", Map.of("name", "retry", "value", job.attempt()));
    }

    private void terminalFailure(UUID id) {
        db.update("UPDATE gw_run SET state='FAILED',lease_until=NULL WHERE id=?", id);
        insert(id, "RUN_ERROR", Map.of("message", "执行失败，查看流程事件和服务端故障记录", "code", "EXECUTION_FAILED"));
    }

    private boolean owned(Job j) {
        return !db.query(
            "SELECT id FROM gw_run WHERE id=? AND attempt=? AND resume_epoch=? AND state='RUNNING' AND lease_until>now() FOR UPDATE",
            (rs, n) -> rs.getObject(1), j.id(), j.attempt(), j.resumeEpoch()).isEmpty();
    }

    @Transactional(rollbackFor = Exception.class)
    public void onFlow(UUID run, String tenant, String owner, String kind, String node, String detail) {
        // 与流程事务一起提交，序列化本 run 的事件发布，重连游标不会跳过迟提交的事件。
        var parents = db.queryForList("SELECT run_id FROM gw_mount WHERE child_id=?", UUID.class, run);
        if (!parents.isEmpty()) {
            UUID parent = parents.get(0);
            var rows = db.queryForList("SELECT state FROM gw_run WHERE id=? AND tenant=? AND owner_id=? FOR UPDATE",
                String.class, parent, tenant, owner);
            if (rows.equals(List.of("RUNNING"))) {
                insert(parent, "CUSTOM", Map.of("name", "child_workflow", "value",
                    Map.of("childRunId", run, "phase", kind, "node", Objects.toString(node, ""), "detail",
                        Objects.toString(detail, ""))));
            }
            return;
        }
        var states = db.query("SELECT state FROM gw_run WHERE id=? AND tenant=? AND owner_id=? FOR UPDATE",
            (rs, n) -> rs.getString(1), run, tenant, owner);
        if (states.isEmpty() || List.of("DONE", "FAILED").contains(states.get(0))) {
            return;
        }
        switch (kind) {
            case "STEP_STARTED", "STEP_FINISHED" -> insert(run, kind, Map.of("stepName", node == null ? "flow" : node));
            case "PAUSED" -> {
                db.update("UPDATE gw_run SET state='PAUSED',lease_until=NULL WHERE id=? AND state='RUNNING'", run);
                insert(run, "STATE_DELTA",
                    Map.of("delta", List.of(Map.of("op", "replace", "path", "/state", "value", "PAUSED"))));
            }
            case "RESUMED" -> {
                db.update(
                    "UPDATE gw_run SET state='QUEUED',attempt=0,available_at=now(),resume_epoch=resume_epoch+1 WHERE id=? AND state='PAUSED'",
                    run);
                insert(run, "CUSTOM", Map.of("name", "resumed", "value", true));
            }
            default -> insert(run, "CUSTOM", Map.of("name", "flow", "value",
                Map.of("phase", kind, "node", node == null ? "" : node, "detail", detail == null ? "" : detail)));
        }
    }

    private void insert(UUID id, String type, Map<String, ?> payload) {
        var event = new LinkedHashMap<String, Object>(payload);
        event.put("type", type);
        event.put("timestamp", System.currentTimeMillis());
        db.update("INSERT INTO gw_event(run_id,event) VALUES(?,?::jsonb)", id, json.write(event));
    }

    public List<Frame> frames(UUID id, long after) {
        return db.query("SELECT seq,event FROM gw_event WHERE run_id=? AND seq>? ORDER BY seq LIMIT 96",
            (rs, n) -> new Frame(rs.getLong(1), json.read(rs.getString(2), JsonNode.class)), id, after);
    }

    /**
     * 受理请求后返回的运行编号和会话编号，供查询和订阅使用。
     */
    public record Ticket(UUID runId, UUID threadId) {
    }

    /**
     * 后台领取的任务快照，携带执行身份、计划和本次写回的租约信息。
     */
    record Job(UUID id, UUID thread, Identity who, Request input, Plan plan, Plan mounted, int attempt, int resumeEpoch,
               RunObservation.Parent trace) {
    }

    /**
     * 供任务查询和 A2A 响应使用的运行状态与答复。
     */
    public record State(UUID runId, UUID threadId, String status, String text) {
    }

    /**
     * 一条带递增游标的持久化事件，用于断线后的增量回放。
     */
    public record Frame(long id, JsonNode event) {
    }
}
