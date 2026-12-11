package cn.ledgerlens.observability;

import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 将生命周期阶段转换为业务日志。已有资产使用的事件开关键与日志动作名保持一致。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class LifecycleLogFormatter {
    public Observation format(String agentName, String action) {
        BizEvent.Layer layer = action.endsWith("_ACTING") || "ACTING_CHUNK".equals(action)
            ? BizEvent.Layer.TOOL : BizEvent.Layer.EXECUTION;
        String outcome = action.startsWith("PRE_") ? "start" : "ok";
        if ("ERROR".equals(action)) {
            outcome = "error";
        }
        return new Observation(layer, action, outcome, Map.of("agent", agentName));
    }

    /**
     * 一条经过归类的审计事件，只携带允许写日志的元数据。
     */
    public record Observation(BizEvent.Layer layer, String action, String outcome, Map<String, String> fields) {
    }
}
