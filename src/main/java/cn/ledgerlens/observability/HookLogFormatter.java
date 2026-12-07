package cn.ledgerlens.observability;

import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.HookEventType;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 将 AgentScope Hook 归一到五个可观测阶段，是日志提取方的第二个 SPI。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class HookLogFormatter {
    public Observation format(HookEvent event) {
        var type = event.getType();
        String agent = event.getAgent() == null ? "unknown" : event.getAgent().getName();
        Stage stage = switch (type) {
            case PRE_CALL, POST_CALL -> Stage.CALL;
            case PRE_REASONING, POST_REASONING, REASONING_CHUNK -> Stage.REASONING;
            case PRE_ACTING, POST_ACTING, ACTING_CHUNK -> Stage.TOOL;
            case PRE_SUMMARY, POST_SUMMARY, SUMMARY_CHUNK -> Stage.SUMMARY;
            case ERROR -> Stage.ERROR;
        };
        String outcome = type == HookEventType.ERROR ? "error" : type.name().startsWith("PRE_") ? "start" : "ok";
        return new Observation(stage, type.name(), outcome, Map.of("agent", agent));
    }

    /**
     * 区分智能体调用、推理、工具执行、摘要和异常事件。
     */
    public enum Stage {CALL, REASONING, TOOL, SUMMARY, ERROR}

    /**
     * 将一次钩子回调整理为日志提供者可以消费的阶段、结果及字段。
     */
    public record Observation(Stage stage, String action, String outcome, Map<String, String> fields) {
    }
}
