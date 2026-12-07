package cn.ledgerlens.observability.hook;

import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.observability.HookLogFormatter;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.hook.ActingEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 同时挂在 AgentScope Hook 与中间件上：Hook 观察调用、推理、工具、摘要和异常五阶段； 中间件补充模型用量与工具结果。它只读事件，不改变模型的推理结果。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public class ObservabilityHook implements Hook, MiddlewareBase {
    private final BizLogger logs;
    private final HookLogFormatter formatter;
    private final ConcurrentHashMap<String, Long> started = new ConcurrentHashMap<>();

    private final Predicate<String> enabled;
    private final Map<String, String> trace;

    ObservabilityHook(BizLogger logs, HookLogFormatter formatter, Predicate<String> enabled) {
        this.enabled = enabled;
        this.trace = logs.traceFields();
        this.logs = logs;
        this.formatter = formatter;
    }

    private static BizEvent.Layer layer(HookLogFormatter.Stage stage) {
        return switch (stage) {
            case CALL, REASONING, SUMMARY, ERROR -> BizEvent.Layer.EXECUTION;
            case TOOL -> BizEvent.Layer.TOOL;
        };
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        if (!enabled.test(event.getType().name()))
            return Mono.just(event);
        var observation = formatter.format(event);
        var fields = new HashMap<>(trace);
        fields.putAll(observation.fields());
        String key = observation.stage().name();
        if (event instanceof ActingEvent acting && acting.getToolUse() != null)
            key += "/" + acting.getToolUse().getId();
        if (event.getType().name().startsWith("PRE_"))
            started.put(key, System.nanoTime());
        if (event.getType().name().startsWith("POST_")) {
            var began = started.remove(key);
            if (began != null)
                fields.put("elapsedMs", Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)));
        }
        logs.record(layer(observation.stage()), observation.action(), observation.outcome(), fields);
        return Mono.just(event);
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext context, AgentInput input,
        java.util.function.Function<AgentInput, Flux<AgentEvent>> next) {
        return next.apply(input).doOnNext(this::recordAgentEvent);
    }

    private void recordAgentEvent(AgentEvent event) {
        if (event instanceof ModelCallEndEvent model && enabled.test("MODEL_USAGE")) {
            logs.modelTokens(model.getUsage());
            logs.record(BizEvent.Layer.EXECUTION, "model.usage", "ok",
                Map.of("replyId", String.valueOf(model.getReplyId()), "usage", String.valueOf(model.getUsage())));
        } else if (event instanceof ToolCallStartEvent call && enabled.test("TOOL_CALL_START")) {
            logs.record(BizEvent.Layer.TOOL, "tool.call", "start",
                Map.of("toolCallId", String.valueOf(call.getToolCallId())));
        } else if (event instanceof ToolResultEndEvent result && enabled.test("TOOL_CALL_RESULT")) {
            logs.record(BizEvent.Layer.TOOL, "tool.result", result.getState().name(),
                Map.of("toolCallId", String.valueOf(result.getToolCallId())));
        } else if (event instanceof AgentResultEvent result && enabled.test("AGENT_RESULT")) {
            String text = result.getResult() == null ? "" : result.getResult().getTextContent();
            logs.record(BizEvent.Layer.EXECUTION, "result.text", "ok",
                Map.of("characters", Integer.toString(text.length())));
        }
    }
}
