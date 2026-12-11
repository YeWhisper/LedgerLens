package cn.ledgerlens.flow.strategy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.*;
import reactor.core.publisher.Mono;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 把“选谁继续、是否结束”交给有明确参数的工具。模型的自然语言正文不作为控制指令解析。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class FlowDecisionTool implements AgentTool {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> choices;
    private final boolean allowDone;
    private final Object decisionLock = new Object();
    private Reply decision;

    private FlowDecisionTool(List<String> choices, boolean allowDone) {
        this.choices = List.copyOf(choices);
        this.allowDone = allowDone;
    }

    public static Optional<FlowDecisionTool> forCall(Plan plan, Call call) {
        if (!call.candidates().isEmpty()) {
            return Optional.of(new FlowDecisionTool(call.candidates(), plan.strategy() == Strategy.SUPERVISOR));
        }
        boolean loopTail =
            plan.strategy() == Strategy.LOOP && plan.nodes().get(plan.nodes().size() - 1).equals(call.node());
        return loopTail ? Optional.of(new FlowDecisionTool(List.of(), true)) : Optional.empty();
    }

    @Override
    public String getName() {
        return "flow_decision";
    }

    @Override
    public String getDescription() {
        return "提交本步骤的总结及执行决定。有候选项且继续委派时填写一个 next 节点。";
    }

    @Override
    public Map<String, Object> getParameters() {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("text", Map.of("type", "string", "minLength", 1, "maxLength", 8000));
        properties.put("done",
            allowDone ? Map.of("type", "boolean") : Map.of("type", "boolean", "enum", List.of(false)));
        if (!choices.isEmpty()) {
            properties.put("next", Map.of("type", "string", "enum", choices));
        }
        return Map.of("type", "object", "properties", properties, "required",
            allowDone ? List.of("text", "done") : List.of("text", "done", "next"), "additionalProperties", false);
    }

    @Override
    public boolean isReturnDirect() {
        return true;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromSupplier(() -> recordDecision(param.getInput()));
    }

    ToolResultBlock recordDecision(Map<String, Object> input) {
        synchronized (decisionLock) {
            if (!(input.get("text") instanceof String text) || text.isBlank() || text.length() > 8000 || !(input.get(
                "done") instanceof Boolean done) || (done && !allowDone)) {
                return ToolResultBlock.error("INVALID_FLOW_DECISION");
            }
            Object next = input.get("next");
            if (next != null && (!(next instanceof String) || !choices.contains(
                next)) || !done && !choices.isEmpty() && next == null) {
                return ToolResultBlock.error("INVALID_FLOW_DESTINATION");
            }
            var value = new Reply(text, done ? null : (String) next, done);
            if (decision != null && !decision.equals(value)) {
                return ToolResultBlock.error("FLOW_DECISION_ALREADY_SET");
            }
            decision = value;
            try {
                return ToolResultBlock.text(JSON.writeValueAsString(decision));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 模型忽略委派工具时本次节点失败，可重试，不固化空的路由决定。 */
    public Reply reply(String recordedToolResult) {
        synchronized (decisionLock) {
            // SDK 会话结果可能已提交而流程 checkpoint 尚未提交。重试只从此工具的持久化证据恢复委派决定。
            if (decision == null && recordedToolResult != null && !recordedToolResult.isBlank()) {
                try {
                    var r = JSON.readValue(recordedToolResult, Reply.class);
                    var args = new HashMap<String, Object>();
                    args.put("text", r.text());
                    args.put("done", r.done());
                    args.put("next", r.next());
                    recordDecision(args);
                } catch (JsonProcessingException failure) {
                    throw new IllegalStateException("FLOW_DECISION_REQUIRED", failure);
                }
            }
            if (decision == null) {
                throw new IllegalStateException("FLOW_DECISION_REQUIRED");
            }
            return decision;
        }
    }
}
