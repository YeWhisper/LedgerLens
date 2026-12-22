package cn.ledgerlens.observability.middleware;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.observability.LifecycleLogFormatter;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import reactor.core.publisher.Flux;

/**
 * 在 Harness 的响应流上观测调用、推理、工具和最终摘要。计时状态属于单次订阅，支持并行工具交错返回。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
final class ObservabilityMiddleware implements MiddlewareBase {
    private final String agentName;
    private final BizLogger logs;
    private final LifecycleLogFormatter formatter;
    private final Predicate<String> enabled;
    private final Map<String, String> trace;

    ObservabilityMiddleware(String agentName, BizLogger logs, LifecycleLogFormatter formatter,
        Predicate<String> enabled) {
        this.agentName = agentName;
        this.logs = logs;
        this.formatter = formatter;
        this.enabled = enabled;
        this.trace = logs.traceFields();
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext context, AgentInput input,
        Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            long start = System.nanoTime();
            RunEvents events = new RunEvents();
            record("PRE_CALL", null, null);
            return Flux.defer(() -> next.apply(input))
                .doOnNext(events::accept)
                .doOnComplete(() -> record("POST_CALL", start, null))
                .doOnError(error -> {
                    if (enabled.test("ERROR")) {
                        try (var scope = FailureLog.bind(trace.get("traceId"))) {
                            record("ERROR", start, null);
                            FailureLog.warn(ObservabilityMiddleware.class, error, "Agent {} failed", agentName);
                        }
                    }
                });
        });
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext context, ReasoningInput input,
        Function<ReasoningInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            long start = System.nanoTime();
            record("PRE_REASONING", null, null);
            return next.apply(input).doOnNext(event -> {
                if (isModelDelta(event)) {
                    record("REASONING_CHUNK", null, null);
                }
            }).doOnComplete(() -> record("POST_REASONING", start, null));
        });
    }

    private static boolean isModelDelta(AgentEvent event) {
        return event instanceof TextBlockDeltaEvent || event instanceof ThinkingBlockDeltaEvent
            || event instanceof ToolCallDeltaEvent;
    }

    private void record(String action, Long started, String toolId) {
        if (!enabled.test(action)) {
            return;
        }
        var observation = formatter.format(agentName, action);
        var fields = new HashMap<>(trace);
        fields.putAll(observation.fields());
        if (started != null) {
            fields.put("elapsedMs", Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
        }
        if (toolId != null) {
            fields.put("toolCallId", toolId);
        }
        logs.record(observation.layer(), observation.action(), observation.outcome(), fields);
    }

    private void recordEvent(BizEvent.Layer layer, String action, String outcome, Map<String, String> fields) {
        var correlated = new HashMap<>(trace);
        correlated.putAll(fields);
        logs.record(layer, action, outcome, correlated);
    }

    /**
     * 在同一订阅内关联模型片段和工具执行编号。只记录结果长度、状态及用量。
     */
    private final class RunEvents {
        private final Map<String, Long> tools = new HashMap<>();
        private Long summaryStart;

        void accept(AgentEvent event) {
            if (event instanceof ExceedMaxItersEvent) {
                // SDK 超出迭代上限后单独发起摘要模型调用，结束事件就是该次模型调用的结束。
                summaryStart = System.nanoTime();
                record("PRE_SUMMARY", null, null);
            } else if (summaryStart != null && isModelDelta(event)) {
                record("SUMMARY_CHUNK", null, null);
            } else if (event instanceof ModelCallEndEvent model) {
                if (summaryStart != null) {
                    record("POST_SUMMARY", summaryStart, null);
                    summaryStart = null;
                }
                if (enabled.test("MODEL_USAGE")) {
                    logs.modelTokens(model.getUsage());
                    var fields = new HashMap<String, String>();
                    fields.put("replyId", String.valueOf(model.getReplyId()));
                    // 供应商缺失用量时 SDK 可能填零；不把未知用量当作实测值。
                    var usage = model.getUsage();
                    if (usage != null && usage.getInputTokens() > 0) {
                        fields.put("inputTokens", Integer.toString(usage.getInputTokens()));
                    }
                    if (usage != null && usage.getOutputTokens() > 0) {
                        fields.put("outputTokens", Integer.toString(usage.getOutputTokens()));
                    }
                    recordEvent(BizEvent.Layer.EXECUTION, "model.usage", "ok", fields);
                }
            } else if (event instanceof ToolResultStartEvent tool) {
                String id = tool.getToolCallId();
                tools.put(id, System.nanoTime());
                record("PRE_ACTING", null, id);
            } else if (event instanceof ToolResultTextDeltaEvent text) {
                record("ACTING_CHUNK", null, text.getToolCallId());
            } else if (event instanceof ToolResultDataDeltaEvent data) {
                record("ACTING_CHUNK", null, data.getToolCallId());
            } else if (event instanceof ToolResultEndEvent tool) {
                String id = tool.getToolCallId();
                record("POST_ACTING", tools.remove(id), id);
                if (enabled.test("TOOL_CALL_RESULT")) {
                    recordEvent(BizEvent.Layer.TOOL, "tool.result", tool.getState().name(),
                        Map.of("toolCallId", String.valueOf(id)));
                }
            } else if (event instanceof ToolCallStartEvent tool && enabled.test("TOOL_CALL_START")) {
                recordEvent(BizEvent.Layer.TOOL, "tool.call", "start",
                    Map.of("toolCallId", String.valueOf(tool.getToolCallId())));
            } else if (event instanceof AgentResultEvent result && enabled.test("AGENT_RESULT")) {
                String text = result.getResult() == null ? "" : result.getResult().getTextContent();
                recordEvent(BizEvent.Layer.EXECUTION, "result.text", "ok",
                    Map.of("characters", Integer.toString(text == null ? 0 : text.length())));
            }
        }
    }
}
