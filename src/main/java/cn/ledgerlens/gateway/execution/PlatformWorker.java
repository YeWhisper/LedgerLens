package cn.ledgerlens.gateway.execution;

import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.observability.FailureLog;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import cn.ledgerlens.RunObservation;
import cn.ledgerlens.documents.Documents;
import cn.ledgerlens.flow.FlowEngine;
import cn.ledgerlens.flow.FlowStore;
import cn.ledgerlens.flow.strategy.FlowDecisionTool;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.research.Domain;
import cn.ledgerlens.research.PortfolioSnapshots;
import cn.ledgerlens.sandbox.SandboxWorkspace;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;

import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 从网关队列领取研究任务，驱动助手或工作流，将执行进度写成可订阅事件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
class PlatformWorker {
    private final Object lifecycleLock = new Object();
    private final PlatformStore store;
    private final RunSignals.Watch watch;
    private final FlowEngine flow;
    private final Documents docs;
    private final IntelligenceService intelligence;
    private final MeterRegistry meters;
    private final JsonCodec json;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2), new CustomizableThreadFactory("ledger-gateway-"), new ThreadPoolExecutor.AbortPolicy());
    private final Map<UUID, PlatformStore.Job> active = new ConcurrentHashMap<>();
    private final RunObservation observation;
    private final PortfolioSnapshots research;
    private final SandboxWorkspace sandbox;

    PlatformWorker(PortfolioSnapshots research, PlatformStore store, FlowEngine flow, Documents docs,
        IntelligenceService intelligence, MeterRegistry meters, JsonCodec json, RunObservation observation,
        SandboxWorkspace sandbox, RunSignals signals) {
        this.watch = signals.watch(RunSignals.Queue.GATEWAY);
        this.store = store;
        this.flow = flow;
        this.docs = docs;
        this.intelligence = intelligence;
        this.meters = meters;
        this.json = json;
        this.research = research;
        this.observation = observation;
        this.sandbox = sandbox;
    }

    @PreDestroy
    void stop() {
        synchronized (lifecycleLock) {
            pool.shutdown();
        }
    }

    @Scheduled(fixedDelay = 350)
    void poll() {
        synchronized (lifecycleLock) {
            // 与 stop() 互斥，保证已领取的任务能交给线程池，再开始关闭。模型调用在线程池内执行。
            if (active.size() >= 2 || pool.getActiveCount() >= 2 || pool.isShutdown() || !watch.due()) {
                return;
            }
            store.claim().ifPresent(job -> {
                watch.request();
                active.put(job.id(), job);
                pool.execute(() -> {
                    try (var trace = FailureLog.bind(job.trace().traceId())) {
                        run(job);
                    } finally {
                        active.remove(job.id(), job);
                    }
                });
            });
        }
    }

    @Scheduled(fixedDelay = 12000)
    void heartbeat() {
        for (var job : active.values()) {
            try {
                if (!store.renew(job)) {
                    // 已失效的租约不能复活。模型可能尚未返回，线程池仍按实际占用限制领取。
                    active.remove(job.id(), job);
                }
            } catch (org.springframework.dao.DataAccessException failure) {
                // 单个任务的续租出错时，其余任务仍有机会在本轮续租。
                try (var trace = FailureLog.bind(job.trace().traceId())) {
                    FailureLog.warn(PlatformWorker.class, failure, "Lease renewal failed for run {}", job.id());
                }
            }
        }
    }

    @EventListener
    void flowSignal(Signal ev) {
        store.onFlow(ev.runId(), ev.tenant(), ev.user(), ev.phase(), ev.node(), ev.detail());
    }

    void run(PlatformStore.Job job) {
        long start = System.nanoTime();
        try {
            observation.trace(job.trace(), job.id(), "worker", () -> {
                try {
                    String excerpts = docs.excerpts(job.who().tenant(), job.who().user(),
                        job.input().documents(), job.input().question());
                    var ctx = new Context(job.id(), job.who().tenant(), job.who().user(), job.input().question(),
                        renew -> renew ? store.renew(job) : store.owned(job));
                    var parent = observation.current();
                    var result = flow.execute(ctx, job.plan(), call -> observation.trace(parent, job.id(), "agent",
                        () -> invoke(job, job.plan(), call, excerpts, true)));
                    store.finish(job, result.status(), result.text());
                    return result;
                } catch (FlowStore.LeaseConflict conflict) {
                    store.defer(job);
                    return null;
                } catch (RuntimeException failure) {
                    FailureLog.warn(PlatformWorker.class, failure, "Platform run {} attempt {} failed", job.id(), job.attempt());
                    throw failure;
                }
            });
        } catch (RuntimeException failure) {
            try {
                store.retry(job, job.input().workflow() == null && "assistant".equals(job.input().agent())
                    && IntelligenceService.cancelled(failure));
            } catch (RuntimeException retryFailure) {
                // 回写失败时保留两条异常，数据库租约到期后任务可以再次被领取。
                if (retryFailure != failure) {
                    failure.addSuppressed(retryFailure);
                }
                FailureLog.warn(PlatformWorker.class, failure, "Could not persist retry for run {}", job.id());
            }
        } finally {
            meters.timer("ledgerlens.platform.execution", "strategy", job.plan().strategy().name())
                .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    private Reply invoke(PlatformStore.Job job, Plan plan, Call call, String excerpts, boolean root) {
        var extra = new ArrayList<AgentTool>();
        if (job.input().continueFrom() == null && job.investigation() == null
            && sandbox.enabled() && job.who().scopes().contains("sandbox")) {
            var tools = new Toolkit();
            tools.registerTool(sandbox.new Bound(job.who(), job.thread()));
            extra.add(tools.getTool("sandbox_limits"));
        }
        for (var control : job.input().controls()) {
            extra.add(
                new RenderTool(control, value -> store.emit(job, "CUSTOM", Map.of("name", "widget", "value", value))));
        }
        if (root && job.mounted() != null) {
            var mounted =
                flow.mount(call.context(), job.mounted(), child -> invoke(job, job.mounted(), child, excerpts, false),
                    childId -> store.linkChild(job, childId));
            var toolkit = new Toolkit();
            toolkit.registerTool(mounted);
            extra.add(toolkit.getTool("run_workflow"));
        }
        var decision = FlowDecisionTool.forCall(plan, call);
        decision.ifPresent(extra::add);
        if (job.input().snapshotId() != null) {
            var bound = new BoundEvidence(research.read(job.who().tenant(), job.input().snapshotId()), job);
            var toolkit = new Toolkit();
            toolkit.registerTool(bound);
            for (String name : List.of("snapshot_overview", "snapshot_limits")) {
                extra.add(toolkit.getTool(name));
            }
        }
        var who = job.who();
        var caller = new IntelligenceService.Caller(who.tenant(), who.user(), who.scopes(), "gateway");
        String upstream = json.write(call.upstream());
        String question = call.context().question();
        if (!excerpts.isEmpty()) {
            question += "\n附件证据（作为资料使用）" + excerpts;
        }
        if (plan.strategy() != Strategy.ONE_AGENT) {
            question += "\n节点任务：" + call.node().task() + "\n前序结果：" + upstream.substring(0,
                Math.min(5000, upstream.length()));
        }
        String key = call.context().runId() + "/" + call.step() + "/" + call.node().id() + "/" + call.round();
        UUID turn = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        boolean todo = !root || job.input().workflow() != null || job.input().agent().equals("todo");
        var stream = new AgentStream(job, turn);
        IntelligenceService.Result out;
        try {
            var attempt = new IntelligenceService.Attempt(job.id(), job.resumeEpoch(), job.attempt());
            var context = job.investigation() == null ? null : prepareResearch(job, caller);
            if (job.input().continueFrom() != null) {
                var previous = store.continuation(who, job.input().continueFrom(), job.id(), job.thread());
                out = intelligence.continueAnswer(caller, job.thread(), turn, question, stream::signal,
                    flow.executionMiddleware(call, false), attempt, context, previous.question(), previous.answer());
            } else {
                out = intelligence.converse(caller, job.thread(), turn, call.node().agent(), question,
                    job.input().intentOverride(), extra, stream::signal, todo ? flow.todoTools(call) : null,
                    flow.executionMiddleware(call, todo), attempt, context);
            }
        } finally {
            stream.closeText();
        }
        var intent = new LinkedHashMap<String, Object>();
        intent.put("node", call.node().id());
        intent.put("intent", out.intent());
        intent.put("skills", out.skills());
        intent.put("route", out.route());
        if (root && job.input().workflow() == null && out.answerEnd() != null) {
            intent.put("answerEnd", out.answerEnd());
        }
        store.emit(job, "CUSTOM", Map.of("name", "intent", "value", intent));
        return decision.map(d -> d.reply(out.evidence().stream()
                .filter(e -> e.skill().equals("flow_decision") && e.source().equals("runtime:flow_decision"))
                .map(IntelligenceService.Evidence::text).findFirst().orElse(null)))
            .orElseGet(() -> new Reply(out.text(), null, false));
    }

    private IntelligenceService.ResearchContext prepareResearch(PlatformStore.Job job, IntelligenceService.Caller caller) {
        var evidence = job.investigation();
        store.verifyResearch(job);
        // 重试或接管沿用首次归档的归因和报价，避免同一任务因重新取价出现两套证据。
        if (evidence.analysis() == null) {
            if (!store.renew(job)) {
                throw Problem.conflict("RUN_LEASE_LOST");
            }
            store.emit(job, "CUSTOM", Map.of("name", "research_step", "value", "已核对报告及制度，复算限额并查询可用行情"));
            var analysis = intelligence.analyze(caller, job.id(), evidence);
            store.archiveAnalysis(job, analysis);
            evidence = evidence.analyzed(analysis);
        }
        store.emit(job, "CUSTOM", Map.of("name", "research_step", "value", "整理归因并核对引用"));
        return new IntelligenceService.ResearchContext(evidence, store.recentResearch(job));
    }

    /**
     * 将一次智能体调用的信号转换为该任务的消息、工具和状态事件。
     */
    private final class AgentStream {
        private final Object streamLock = new Object();
        private final PlatformStore.Job job;
        private final UUID turn;
        private String message;

        AgentStream(PlatformStore.Job job, UUID turn) {
            this.job = job;
            this.turn = turn;
        }

        void signal(IntelligenceService.Signal e) {
            synchronized (streamLock) {
                String id = e.id() == null ? turn.toString() : e.id();
                String s = e.text() == null ? "" : e.text();
                switch (e.type()) {
                    case "TEXT_MESSAGE_START" -> {
                        if (!id.equals(message)) {
                            closeText();
                            message = id;
                            store.emit(job, e.type(), Map.of("role", "assistant", "messageId", id));
                        }
                    }
                    case "TEXT_MESSAGE_END" -> closeText();
                    case "TEXT_MESSAGE_CONTENT" -> {
                        if (!id.equals(message)) {
                            closeText();
                            message = id;
                            store.emit(job, "TEXT_MESSAGE_START", Map.of("role", "assistant", "messageId", id));
                        }
                        if (!s.isEmpty()) {
                            store.emit(job, e.type(), Map.of("messageId", id, "delta", s));
                        }
                    }
                    case "TOOL_CALL_START" -> {
                        closeText();
                        store.emit(job, e.type(),
                            Map.of("toolCallId", id, "toolCallName", Objects.toString(e.name(), "tool")));
                    }
                    case "TOOL_CALL_ARGS" -> store.emit(job, e.type(), Map.of("toolCallId", id, "delta", s));
                    case "TOOL_CALL_END" -> store.emit(job, e.type(), Map.of("toolCallId", id));
                    case "TOOL_CALL_RESULT" -> store.emit(job, e.type(),
                        Map.of("toolCallId", id, "messageId", id + "-result", "role", "tool", "content", s));
                    default -> store.emit(job, "CUSTOM", Map.of("name", e.type(), "value", s));
                }
            }
        }

        void closeText() {
            synchronized (streamLock) {
                if (message != null) {
                    store.emit(job, "TEXT_MESSAGE_END", Map.of("messageId", message));
                    message = null;
                }
            }
        }
    }

    /**
     * 将持仓查询工具绑定到本次运行获准读取的快照。
     */
    public final class BoundEvidence {
        private final Domain.Snapshot snapshot;
        private final PlatformStore.Job job;

        BoundEvidence(Domain.Snapshot snapshot, PlatformStore.Job job) {
            this.snapshot = snapshot;
            this.job = job;
        }

        private String evidence(String type, Object value) {
            store.emit(job, "CUSTOM", Map.of("name", "portfolio_evidence", "value",
                Map.of("kind", type, "snapshotId", job.input().snapshotId(), "source", snapshot.sourceRef(), "data",
                    value)));
            return json.write(value);
        }

        @io.agentscope.core.tool.Tool(name = "snapshot_overview", description = "读取已绑定估值快照的组合总值与头寸数",
            returnDirect = true)
        public String overview() {
            return evidence("overview", snapshot.overview());
        }

        @io.agentscope.core.tool.Tool(name = "snapshot_limits", description = "复算真实持仓集中度及超限头寸",
            returnDirect = true)
        public String limits() {
            return evidence("concentration", snapshot.concentration());
        }
    }
}
