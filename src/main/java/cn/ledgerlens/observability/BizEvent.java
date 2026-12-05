package cn.ledgerlens.observability;

import java.time.Instant;
import java.util.Map;

/** 一条可审计业务事件。fields 只放标识、计数和枚举，禁止放提示词、令牌或完整工具参数。 */
public record BizEvent(Instant at, Layer layer, String action, String outcome, String traceId, String spanId,
                       Map<String, String> fields) {
    public BizEvent {
        at = at == null ? Instant.now() : at;
        fields = fields == null ? Map.of() : Map.copyOf(fields);
    }

    public enum Layer {GATEWAY, PRESENTATION, INTENT, EXECUTION, TOOL, KNOWLEDGE}
}
