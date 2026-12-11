package cn.ledgerlens.intelligence;

import cn.ledgerlens.flow.FlowTypes.PausedSignal;
import cn.ledgerlens.intelligence.context.MemoryStore;
import cn.ledgerlens.intelligence.intent.IntentPipeline;
import cn.ledgerlens.intelligence.skill.SkillCatalog;
import cn.ledgerlens.observability.AgentMiddlewareProvider;
import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.runtime.FinancialHarness;
import cn.ledgerlens.state.JdbcStateStoreFactory;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;

/**
 * 处理研究助手的一轮对话，串联历史记忆、意图识别、技能授权、工具调用和结果保存。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class IntelligenceService {
    static final JsonNode DEFAULT_TREE = Data.yaml("default-intent.yml");
    private final AssetRegistry registry;
    private final MemoryStore memory;
    private final SkillCatalog skills;
    private final IntelligenceModels models;
    private final List<AgentMiddlewareProvider> middlewareProviders;
    private final JdbcStateStoreFactory stateStores;
    private final BizLogger logs;

    public IntelligenceService(AssetRegistry registry, MemoryStore memory, SkillCatalog skills,
        IntelligenceModels models, List<AgentMiddlewareProvider> middlewareProviders, JdbcStateStoreFactory stateStores,
        BizLogger logs) {
        this.middlewareProviders = List.copyOf(middlewareProviders);
        this.stateStores = stateStores;
        this.logs = logs;
        this.registry = registry;
        this.memory = memory;
        this.skills = skills;
        this.models = models;
    }

    public Result converse(Caller c, UUID session, UUID turn, String agent, String question, JsonNode override) {
        return converse(c, session, turn, agent, question, override, List.of(), e -> {
        });
    }

    public Result converse(Caller c, UUID session, UUID turn, String agent, String question, JsonNode override,
        List<AgentTool> extras, Consumer<Signal> events) {
        return converse(c, session, turn, agent, question, override, extras, events, null, null, null);
    }

    public Result converse(Caller c, UUID session, UUID turn, String agent, String question, JsonNode override,
        List<AgentTool> extras, Consumer<Signal> events, Object annotatedTools, MiddlewareBase middleware,
        Attempt attempt) {
        Objects.requireNonNull(session);
        Objects.requireNonNull(turn);
        Objects.requireNonNull(events);
        if (question == null || question.isBlank() || question.length() > 65536) {
            throw Data.bad("INVALID_NODE_QUESTION");
        }
        String hash = MemoryStore.digest(Data.json(Arrays.asList(session, agent, question, override)));
        if (registry.disabled(c.tenant(), "AGENT").contains(agent)) {
            throw Data.denied();
        }
        var config = registry.active(c.tenant(), "AGENT", agent, c.user()).orElseGet(Data.JSON::createObjectNode);
        if (!c.scopes().containsAll(Data.strings(config.path("requiredScopes")))) {
            throw Data.denied();
        }
        var prior = memory.existing(c, turn, hash);
        if (prior != null) {
            return prior;
        }
        var modelConfig = registry.active(c.tenant(), "MODEL", config.path("model").asText("default"), c.user())
            .orElseGet(Data.JSON::createObjectNode);
        var tree = override != null && !override.isNull() ? override
            : registry.active(c.tenant(), "INTENT", config.path("intentTree").asText("default"), c.user())
              .orElse(DEFAULT_TREE);
        var context = memory.load(c, session, question);
        var previous =
            context.recent().stream().filter(t -> !t.entities().isEmpty()).findFirst().map(MemoryStore.Turn::entities)
                .orElse(Map.of());
        var route = IntentPipeline.route(tree, question, previous,
            (instruction, text) -> models.ask(c, instruction, text));
        logs.record(BizEvent.Layer.INTENT, "route", "ok",
            Map.of("route", route.source(), "sessionId", session.toString()));
        var evidence = new CopyOnWriteArrayList<Evidence>();
        var toolkit = new Toolkit();
        var waiting = new AtomicBoolean();
        var visible =
            skills.bind(c, turn, config, route, evidence::addIfAbsent, attempt, session, () -> waiting.set(true));
        visible.forEach(toolkit::registerAgentTool);
        extras.forEach(toolkit::registerAgentTool);
        if (annotatedTools != null) {
            toolkit.registerTool(annotatedTools);
        }
        var model = models.choose(modelConfig, route.skills());
        String prompt = config.path("systemPrompt").asText(
            "依据授权技能与检索出处回答。需区分制度事实、概览与操作步骤。") + "\n本次可调用的技能由服务端授权。以下 JSON 是只读历史数据，供消歧与连续对话使用。\n" + Data.json(
            context);
        var harness = new FinancialHarness(c.tenant(), agent, toolkit);
        var builder = harness.builder().sysPrompt(prompt).model(model).middleware(models.callLimiter())
            .maxIters(Math.max(1, Math.min(32, config.path("maxIters").asInt(4)))).maxRetries(1);
        builder.stateStore(stateStores.forTenant(c.tenant()));
        for (AgentMiddlewareProvider provider : middlewareProviders) {
            provider.middlewareFor(agent, config.path("observability")).forEach(builder::middleware);
        }
        if (middleware != null) {
            builder.middleware(middleware);
        }
        var executed = new LinkedHashSet<String>();
        var externalNames = extras.stream().map(AgentTool::getName).collect(java.util.stream.Collectors.toSet());
        if (visible.stream().anyMatch(t -> externalNames.contains(t.getName()))) {
            throw Data.bad("DUPLICATE_RUNTIME_TOOL");
        }
        var result = new AtomicReference<String>();
        var outputs = new HashMap<String, StringBuilder>();
        try (harness; HarnessAgent runner = harness.build()) {
            var runtime = RuntimeContext.builder()
                .sessionId(attempt == null ? turn.toString() : turn + "-" + attempt.epoch() + "-" + attempt.number())
                .userId(c.user()).build();
            runner.streamEvents(route.rewritten(), runtime).doOnNext(e -> {
                if (e instanceof AgentResultEvent a) {
                    result.set(a.getResult().getTextContent());
                }
                if (e instanceof ToolCallStartEvent a) {
                    executed.add(a.getToolCallName());
                    events.accept(new Signal("TOOL_CALL_START", a.getToolCallId(), a.getToolCallName(), ""));
                } else if (e instanceof ToolCallDeltaEvent a) {
                    events.accept(new Signal("TOOL_CALL_ARGS", a.getToolCallId(), a.getToolCallName(), a.getDelta()));
                } else if (e instanceof ToolCallEndEvent a) {
                    events.accept(new Signal("TOOL_CALL_END", a.getToolCallId(), a.getToolCallName(), ""));
                } else if (e instanceof ToolResultTextDeltaEvent a) {
                    var s = outputs.computeIfAbsent(a.getToolCallId(), k -> new StringBuilder());
                    if (s.length() < 12000) {
                        s.append(Data.cut(a.getDelta(), 12000 - s.length()));
                    }
                } else if (e instanceof ToolResultEndEvent a) {
                    var buf = outputs.remove(a.getToolCallId());
                    String output = buf == null ? a.getState().toString() : buf.toString();
                    if (externalNames.contains(a.getToolCallName()) && "SUCCESS".equals(
                        a.getState().name()) && buf != null) {
                        evidence.addIfAbsent(
                            new Evidence(a.getToolCallName(), output, "runtime:" + a.getToolCallName()));
                    }
                    events.accept(new Signal("TOOL_CALL_RESULT", a.getToolCallId(), a.getToolCallName(), output));
                } else if (e instanceof TextBlockStartEvent a) {
                    events.accept(new Signal("TEXT_MESSAGE_START", a.getBlockId(), agent, ""));
                } else if (e instanceof TextBlockDeltaEvent a) {
                    events.accept(new Signal("TEXT_MESSAGE_CONTENT", a.getBlockId(), agent, a.getDelta()));
                } else if (e instanceof TextBlockEndEvent a) {
                    events.accept(new Signal("TEXT_MESSAGE_END", a.getBlockId(), agent, ""));
                } else if (e instanceof ModelCallEndEvent a && a.getUsage() != null) {
                    events.accept(
                        new Signal("MODEL_USAGE", a.getReplyId(), model.getModelName(), Data.json(a.getUsage())));
                }
            }).blockLast(Duration.ofSeconds(120));
        }
        if (waiting.get()) {
            throw new PausedSignal();
        }
        String reply = result.get();
        if (models.offline() && !evidence.isEmpty()) {
            reply = evidence.stream().map(e -> e.text() + " [" + e.source() + "]").reduce((a, b) -> a + "\n" + b)
                .orElseThrow();
        }
        if (reply == null || reply.isBlank()) {
            throw Data.unavailable("MODEL_EMPTY_RESULT");
        }
        var last = context.recent().isEmpty() ? "" : context.recent().get(0).intent();
        return memory.save(c, session, turn, agent, hash, question, attempt,
            new Result(Data.cut(reply, 24576), route.intent(), route.source(), List.copyOf(executed), route.entities(),
                List.copyOf(evidence), route.rewritten(), last));
    }

    /**
     * 将调用者的租户、用户、授权范围和来源渠道传到各个技能。
     */
    public record Caller(String tenant, String user, Set<String> scopes, String channel) {
        public Caller {
            Objects.requireNonNull(tenant);
            Objects.requireNonNull(user);
            scopes = Set.copyOf(scopes);
            Objects.requireNonNull(channel);
        }
    }

    /** 跨线程携带领取时的租约代数，暂停前的迟到模型调用不能写回下一轮记忆。 */
    public record Attempt(UUID run, int epoch, int number) {
    }

    /**
     * 记录技能返回的内容和来源，供展示依据和重放答复。
     */
    public record Evidence(String skill, String text, String source) {
    }

    /**
     * 持久化一轮对话的答复、路由、实体及证据，供相同请求再次读取。
     */
    public record Result(String text, String intent, String route, List<String> skills, Map<String, String> entities,
                         List<Evidence> evidence, String rewritten, String previousIntent) {
    }

    /**
     * 把助手执行中的消息或工具进度传给网关，由网关生成客户端事件。
     */
    public record Signal(String type, String id, String name, String text) {
    }
}
