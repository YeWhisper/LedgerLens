package cn.ledgerlens.gateway.execution;

import cn.ledgerlens.RunObservation;
import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.dispatch.SubmissionLimit;
import cn.ledgerlens.documents.Documents;
import cn.ledgerlens.flow.FlowTypes.Node;
import cn.ledgerlens.flow.FlowTypes.Plan;
import cn.ledgerlens.flow.FlowTypes.Strategy;
import cn.ledgerlens.intelligence.context.PolicyResearch;
import cn.ledgerlens.intelligence.context.PolicyResearch.Analysis;
import cn.ledgerlens.intelligence.connector.EnterpriseTools;
import cn.ledgerlens.intelligence.context.PolicyResearch.Investigation;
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
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static cn.ledgerlens.gateway.execution.PlatformInput.Request;

/**
 * 持久化助手任务、租约和事件，使后台执行与浏览器连接可以独立恢复。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class PlatformStore {
    private final ThreadAccess threads; // 线程访问
    private final PortfolioSnapshots research; // 研究对象快照
    private final PolicyResearch policyResearch; // 策略研究
    private final GatewayMapper gateway; // 网关映射
    private final ObjectMapper mapper; // JSON映射器
    private final JsonCodec json; // JSON编码器
    private final RunSignals signals; // 运行信号
    private final SubmissionLimit limit; // 提交限制
    private final AssetRegistry assets; // 资产注册
    private final Documents docs; // 文档
    private final RunObservation observation; // 运行观察
    private final BizLogger logs; // 业务日志
    private final cn.ledgerlens.intelligence.connector.UserEntitlements entitlements; // 用户权限
    private final org.springframework.transaction.support.TransactionTemplate tx; // 事务模板

    PlatformStore(ThreadAccess threads, PortfolioSnapshots research, GatewayMapper gateway, ObjectMapper mapper,
        JsonCodec json, AssetRegistry assets, Documents docs, RunObservation observation, BizLogger logs,
        PolicyResearch policyResearch,
        cn.ledgerlens.intelligence.connector.UserEntitlements entitlements,
        org.springframework.transaction.support.TransactionTemplate tx, RunSignals signals, SubmissionLimit limit) {
        this.limit = limit;
        this.signals = signals;
        this.threads = threads;
        this.research = research;
        this.policyResearch = policyResearch;
        this.gateway = gateway;
        this.mapper = mapper;
        this.json = json;
        this.assets = assets;
        this.docs = docs;
        this.observation = observation;
        this.logs = logs;
        this.entitlements = entitlements;
        this.tx = tx;
    }

    /**
     * SHA-256摘要
     * @param s
     * @return
     */
    static String sha256(String s) {
        try {
            // 把二进制转成十六进制
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Ticket submit(Identity who, Request input) {
        limit.check(who.tenant());
        UUID runId = input.runId() == null ? UUID.randomUUID() : input.runId();
        // 指纹
        String fingerprint = sha256(json.write(input));
        Optional<Ticket> replay = replay(who, runId, fingerprint);
        // 有任务
        if (replay.isPresent()) {
            return replay.get();
        }
        // 获取有没有先前的任务
        var prior = input.threadId() == null ? null : previousInvestigation(who, input.threadId());
        var focus = prior == null ? input.focus() : prior.focus();

        // focus 不为null 进入研究模式 限制用户传入的参数
        if (focus != null && (input.workflow() != null || !"assistant".equals(input.agent())
            || input.snapshotId() != null || (input.intentOverride() != null && !input.intentOverride().isNull())
            || !input.documents().isEmpty()
            || !input.controls().isEmpty())) {
            throw Problem.bad("RESEARCH_CONTEXT_LOCKED");
        }
        Plan plan;
        if (input.workflow() == null) {
            // 无工作流，使用默认计划
            plan =
                new Plan(Strategy.ONE_AGENT, List.of(new Node("answer", input.agent(), "回答本轮用户问题", List.of())),
                    1);
        } else {
            // 有工作流，使用工作流计划
            // assets.active 获取ops的版本配置，如果不存在则抛出异常
            Optional<JsonNode> spec = assets.active(who.tenant(), "WORKFLOW", input.workflow(), who.user()).orElseThrow(Problem::missing)
                .asOptional();
            plan = mapper.convertValue(spec, Plan.class);
        }
        // 检查代理
        checkAgents(who, plan);
        Plan mounted = null;
        if (focus == null && input.continueFrom() == null && plan.strategy() == Strategy.ONE_AGENT) {
            // 获取挂载的工作流
            var ref = assets.active(who.tenant(), "AGENT", plan.nodes().get(0).agent(), who.user())
                .map(v -> v.path("mountedWorkflow").asText("")).orElse("");
            if (!ref.isBlank()) {
                // 获取挂载的工作流配置
                var spec = assets.active(who.tenant(), "WORKFLOW", ref, who.user()).orElseThrow(Problem::missing);
                mounted = mapper.convertValue(spec, Plan.class);
                checkAgents(who, mounted);
            }
        }
        final Plan pinned = mounted;
        String question = InputPrivacy.redact(input.question(), 3000);
        Investigation investigation;
        if (input.continueFrom() != null && prior != null) {
            // 专项续写使用同一份归档，复核权限和版本，不重新查询行情。
            if (prior.analysis() == null) {
                throw Problem.conflict("CONTINUATION_UNAVAILABLE");
            }
            policyResearch.verify(who, prior);
            investigation = prior;
        } else {
            investigation = focus == null ? null : policyResearch.investigate(who, focus, question, prior);
        }
        // 对外授权已完成，事务只对通过审核的计划快照做入队、配额和幂等检查。
        return tx.execute(t -> enqueue(who, input, runId, fingerprint, plan, pinned, question, investigation));
    }

    /**
     * 从本人历史任务恢复
     * @param who
     * @param thread
     * @return
     */
    private Investigation previousInvestigation(Identity who, UUID thread) {
        var stored = gateway.latestEvidence(thread, who.tenant(), who.user());
        return stored == null ? null : authorizedInvestigation(who, stored);
    }

    /**
     * 授权调查
     * @param who
     * @param stored
     * @return
     */
    private Investigation authorizedInvestigation(Identity who, String stored) {
        var investigation = json.read(stored, Investigation.class);
        if (!who.scopes().contains("research") || !who.scopes().containsAll(investigation.previous().requiredScopes())
            || !who.scopes().containsAll(investigation.current().requiredScopes())) {
            throw new Problem(HttpStatus.FORBIDDEN, "RESEARCH_SCOPE_REQUIRED");
        }
        // 行情可单独撤权。历史读取时只隐藏报价，保留仍获授权的持仓归因。
        if (investigation.analysis() != null && !who.scopes().contains(EnterpriseTools.QUOTE_SCOPE)) {
            return investigation.analyzed(investigation.analysis().withoutQuote());
        }
        return investigation;
    }
    /**
     * 播放任务
     * @param who
     * @param runId
     * @param fingerprint
     * @return
     */

    private Optional<Ticket> replay(Identity who, UUID runId, String fingerprint) {
        // 查询同一租户下本人提交的网关任务
        GatewayRun run = gateway.findSubmission(runId, who.tenant(), who.user());
        if (run == null) {
            return Optional.empty();
        }
        // 验证指纹
        if (!fingerprint.equals(run.getFingerprint())) {
            throw Problem.conflict("RUN_ID_REUSED");
        }
        return Optional.of(new Ticket(runId, run.getThreadId()));
    }
    /**
     * 入队
     * @param who
     * @param input
     * @param id
     * @param fingerprint
     * @param plan
     * @param mounted
     * @param question
     * @param investigation
     * @return
     */

    private Ticket enqueue(Identity who, Request input, UUID id, String fingerprint, Plan plan, Plan mounted,
        String question, Investigation investigation) {
        gateway.lockTenant(who.tenant());
        var replay = replay(who, id, fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        if (gateway.activeCount(who.tenant()) >= 100) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_QUEUE_FULL");
        }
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
        String title = investigation == null ? question : investigation.focus().instrument() + " · "
            + investigation.selection().current().asOf() + " · " + question;
        gateway.ensureThread(thread, who.tenant(), who.user(), title.substring(0, Math.min(70, title.length())));
        threads.requireOwner(who, thread);
        if (gateway.activeThread(thread)) {
            throw Problem.conflict("THREAD_HAS_ACTIVE_RUN");
        }
        if (input.continueFrom() != null) {
            continuation(who, input.continueFrom(), id, thread);
        }
        var persisted =
            new Request(thread, id, question, input.workflow(), input.agent(), input.documents(), input.controls(),
                input.intentOverride(), input.snapshotId(), null, input.continueFrom());
        var parent = observation.current();
        var submission = new GatewayMapper.Submission(id, thread, who.tenant(), who.user(), fingerprint,
            json.write(persisted), json.write(who.scopes()), json.write(plan), mounted == null ? null : json.write(mounted),
            parent.traceId(), parent.spanId(), parent.sampled(), investigation == null ? null : json.write(investigation));
        int count = gateway.enqueue(submission);
        if (count == 0) {
            throw Problem.conflict("RUN_ID_UNAVAILABLE");
        }
        signals.queued(RunSignals.Queue.GATEWAY);
        insert(id, "RUN_STARTED", Map.of("runId", id, "threadId", thread));
        insert(id, "MESSAGES_SNAPSHOT",
            Map.of("messages", List.of(Map.of("id", id + "-user", "role", "user", "content", question))));
        insert(id, "STATE_SNAPSHOT", Map.of("snapshot", Map.of("state", "QUEUED", "controls", input.controls())));
        if (investigation != null) {
            insert(id, "CUSTOM", Map.of("name", "holding_research", "value", investigation.analyzed(null)));
            if (investigation.analysis() != null) {
                // 行情只出现在按订阅者当前权限过滤的事件里。
                insert(id, "CUSTOM", Map.of("name", "holding_analysis", "value", investigation.analysis()));
            }
        }
        if ("warn".equalsIgnoreCase(decision.action())) {
            insert(id, "CUSTOM", Map.of("name", "gateway_warning", "value", Map.of("score", decision.score())));
        }
        return new Ticket(id, thread);
    }

    /**
     * 检查代理
     * @param who
     * @param plan
     */
    private void checkAgents(Identity who, Plan plan) {
        var disabled = assets.disabled(who.tenant(), "AGENT");
        for (Node node : plan.nodes()) {
            // 每一个节点都会检查代理权限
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
        gateway.linkChild(child, job.id());
    }

    public State state(Identity who, UUID id) {
        // 轮询、事件流与回放都经过此授权入口。撤销制度权限后，不再返回含受限原文的事件或答复。
        var row = gateway.state(id, who.tenant(), who.user(), json.write(who.scopes())).orElseThrow(Problem::missing);
        return new State(id, row.thread(), row.state(), row.result(), row.answerEnd());
    }

    GatewayMapper.Continuation continuation(Identity who, UUID source, UUID current, UUID thread) {
        return gateway.continuation(source, current, thread, who.tenant(), who.user(), json.write(who.scopes()))
            .orElseThrow(() -> Problem.conflict("CONTINUATION_UNAVAILABLE"));
    }

    public List<Map<String, Object>> history(Identity who, UUID thread) {
        threads.requireOwner(who, thread);
        var rows = gateway.history(thread, who.tenant(), who.user());
        for (var row : rows) {
            // 已结束的轮次只回放工具名，进行中的轮次由事件流从头恢复，避免重复展示。
            if (row.get("toolCallNames") instanceof String names) {
                row.put("toolCallNames", json.read(names, String[].class));
            }
            String stored = (String) row.remove("investigation");
            if (stored != null) {
                row.put("investigation", authorizedInvestigation(who, stored));
            }
        }
        return rows;
    }

    /** 只取本会话已完成的问题和回答，避免把其他组合的长期记忆引入当前分析。 */
    List<Map<String, Object>> recentResearch(Job job) {
        return gateway.recentResearch(job.thread(), job.who().tenant(), job.who().user(), json.write(job.who().scopes()));
    }

    void verifyResearch(Job job) {
        checkAgents(job.who(), job.plan());
        policyResearch.verify(job.who(), job.investigation());
    }

    /** 不在事务中等待行情。补充证据和回放事件在同一行锁下提交。 */
    @Transactional(rollbackFor = Exception.class)
    public void archiveAnalysis(Job job, Analysis analysis) {
        if (gateway.archiveAnalysis(job.id(), job.who().tenant(), job.who().user(), job.attempt(),
            job.resumeEpoch(), json.write(analysis)) != 1) {
            throw Problem.conflict("RUN_LEASE_LOST");
        }
        insert(job.id(), "CUSTOM", Map.of("name", "holding_analysis", "value", analysis));
    }

    public List<Map<String, Object>> threads(Identity who) {
        return gateway.threads(who.tenant(), who.user());
    }

    @Transactional(rollbackFor = Exception.class)
    public Optional<Job> claim() {
        // 用数据库时钟发放租约，SDK 推理发生在提交事务之后。长任务由独立的心跳续约。
        var row = gateway.lockNext();
        if (row == null) {
            return Optional.empty();
        }
        var who = new Identity(row.getTenant(), row.getOwnerId(), Set.of(json.read(row.getScopes(), String[].class)));
        // 过期接管沿用业务尝试次数，必须更换轮次以隔离迟到的事件、记忆和审批写入。
        boolean takeover = "RUNNING".equals(row.getState());
        var job = new Job(row.getId(), row.getThreadId(), who, json.read(row.getPayload(), Request.class),
            json.read(row.getPlan(), Plan.class), row.getMountedPlan() == null ? null : json.read(row.getMountedPlan(), Plan.class),
            takeover ? row.getAttempt() : row.getAttempt() + 1, takeover ? row.getResumeEpoch() + 1 : row.getResumeEpoch(),
            row.getInvestigation() == null ? null : authorizedInvestigation(who, row.getInvestigation()),
            new RunObservation.Parent(row.getParentTraceId(), row.getParentSpanId(), row.getParentSampled()));
        gateway.startAttempt(job.attempt(), job.resumeEpoch(), job.id());
        insert(job.id(), "CUSTOM", Map.of("name", "execution_attempt", "value", job.attempt()));
        return Optional.of(job);
    }

    boolean renew(Job j) {
        return gateway.renew(j.id(), j.attempt(), j.resumeEpoch()) == 1;
    }

    /** 领取与进入流程之间若发生竞争，延迟再查，不记录业务失败。 */
    @Transactional(rollbackFor = Exception.class)
    public void defer(Job job) {
        if (owned(job)) {
            gateway.defer(job.id());
        }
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
        if (paused && gateway.ready(j.id())) {
            // 用户可能在旧 worker 把 PAUSED 写回网关之前就按了恢复。
            gateway.requeue(j.id());
            signals.queued(RunSignals.Queue.GATEWAY);
            return;
        }
        gateway.finish(paused ? "PAUSED" : "DONE", text, j.id());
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
        retry(job, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public void retry(Job job, boolean cancelled) {
        if (!owned(job)) {
            return;
        }
        // 流程提交与网关终态分属两个事务，后者失败时由下一轮回放已提交的结果。
        if (gateway.liveOrSucceeded(job.id(), job.who().tenant(), job.who().user())) {
            gateway.defer(job.id());
            return;
        }
        if (cancelled) {
            gateway.fail(job.id());
            insert(job.id(), "RUN_ERROR", Map.of("code", "ASSISTANT_INTERRUPTED", "message", "回答已中断"));
            return;
        }
        if (job.input().continueFrom() != null || job.attempt() >= 3) {
            terminalFailure(job.id());
            return;
        }
        gateway.retry(job.id());
        insert(job.id(), "CUSTOM", Map.of("name", "retry", "value", job.attempt()));
    }

    private void terminalFailure(UUID id) {
        gateway.fail(id);
        insert(id, "RUN_ERROR", Map.of("message", "执行失败，查看流程事件和服务端故障记录", "code", "EXECUTION_FAILED"));
    }

    boolean owned(Job j) {
        return gateway.lockLease(j.id(), j.attempt(), j.resumeEpoch()) != null;
    }

    @Transactional(rollbackFor = Exception.class)
    public void onFlow(UUID run, String tenant, String owner, String kind, String node, String detail) {
        // 与流程事务一起提交，序列化本 run 的事件发布，重连游标不会跳过迟提交的事件。
        var parents = gateway.parentRuns(run);
        if (!parents.isEmpty()) {
            UUID parent = parents.get(0);
            var rows = gateway.lockState(parent, tenant, owner);
            if (rows.equals(List.of("RUNNING"))) {
                insert(parent, "CUSTOM", Map.of("name", "child_workflow", "value",
                    Map.of("childRunId", run, "phase", kind, "node", Objects.toString(node, ""), "detail",
                        Objects.toString(detail, ""))));
            }
            return;
        }
        var states = gateway.lockState(run, tenant, owner);
        if (states.isEmpty() || List.of("DONE", "FAILED").contains(states.get(0))) {
            return;
        }
        switch (kind) {
            case "STEP_STARTED", "STEP_FINISHED" -> insert(run, kind, Map.of("stepName", node == null ? "flow" : node));
            case "PAUSED" -> {
                gateway.pause(run);
                insert(run, "STATE_DELTA",
                    Map.of("delta", List.of(Map.of("op", "replace", "path", "/state", "value", "PAUSED"))));
            }
            case "RESUMED" -> {
                gateway.resume(run);
                signals.queued(RunSignals.Queue.GATEWAY);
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
        gateway.appendEvent(id, json.write(event));
        signals.appended(id);
    }

    public List<Frame> frames(Identity who, UUID id, long after) {
        return gateway.frames(id, after).stream()
            .map(row -> {
                var event = json.read(row.event(), JsonNode.class);
                // 事件保存的是取证时的原始结果，断线续传和时间线回放都要按当前权限过滤。
                if ("holding_analysis".equals(event.path("name").asText())
                    && !who.scopes().contains(EnterpriseTools.QUOTE_SCOPE)) {
                    ((ObjectNode) event.path("value")).remove("quote");
                }
                return new Frame(row.id(), event);
            }).toList();
    }

    /**
     * 受理请求后返回的运行编号和会话编号，供查询和订阅使用。
     *
     * @param runId 已受理的任务编号，用于查询状态或订阅该任务的事件
     * @param threadId 任务所属的会话编号，后续追问时传回此编号
     */
    public record Ticket(UUID runId, UUID threadId) {
    }

    /**
     * 后台领取的任务快照，携带执行身份、计划和本次写回的租约信息。
     *
     * @param id 本次领取的任务编号，同一任务重试时保持不变
     * @param thread 任务所属的会话编号，用于关联上下文
     * @param who 从提交记录恢复的执行身份，包含租户、用户及其权限范围
     * @param input 从入队记录恢复的请求，包含脱敏后的问题和本轮绑定的资源
     * @param plan 提交时确定的主执行计划，指定参与的智能体和执行顺序
     * @param mounted 主智能体可调用的子工作流计划，未挂载时为 {@code null}
     * @param attempt 业务尝试序号，从 1 开始，只有业务失败重试时加 1
     * @param resumeEpoch 暂停恢复、过期接管或占用退避时递增的轮次，用于阻止旧执行者写回结果
     * @param investigation 研究任务使用的持仓对比和制度证据，普通对话时为 {@code null}
     * @param trace 提交请求的父链路信息，用于将后台执行关联到原请求
     */
    record Job(UUID id, UUID thread, Identity who, Request input, Plan plan, Plan mounted, int attempt, int resumeEpoch,
               Investigation investigation, RunObservation.Parent trace) {
    }

    /**
     * 供任务查询和 A2A 响应使用的运行状态与答复。
     *
     * @param runId 当前查询的任务编号
     * @param threadId 该任务所属的会话编号
     * @param status 任务当前的执行状态，例如 {@code QUEUED} 表示排队中，{@code RUNNING} 表示执行中
     * @param text 任务保存的答复正文，尚无答复时为 {@code null}
     * @param answerEnd 研究回答的结束标记，用于事件流提前关闭后的状态恢复
     */
    public record State(UUID runId, UUID threadId, String status, String text, String answerEnd) {
    }

    /**
     * 一条带递增游标的持久化事件，用于断线后的增量回放。
     *
     * @param id 事件序号，断线重连时使用最后收到的序号获取后续事件
     * @param event 已解析的 JSON 事件，包含事件类型及对应数据
     */
    public record Frame(long id, JsonNode event) {
    }
}
