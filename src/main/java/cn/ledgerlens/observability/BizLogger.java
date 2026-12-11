package cn.ledgerlens.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务日志的统一入口。控制台保留便于阅读的文本，Provider 负责结构化输出。 指标标签来自固定分层、受控动作和结果，避免把用户问题或 session 直接变成高基数标签。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class BizLogger {
    private static final Logger LOG = LoggerFactory.getLogger("ledgerlens.business");
    private final Tracer tracer;
    private final MeterRegistry meters;
    private final BizLoggerProvider[] providers;

    public BizLogger(Tracer tracer, MeterRegistry meters, java.util.List<BizLoggerProvider> providers) {
        this.tracer = tracer;
        this.meters = meters;
        this.providers = providers.toArray(BizLoggerProvider[]::new);
    }

    public void modelTokens(io.agentscope.core.model.ChatUsage usage) {
        if (usage == null) {
            return;
        }
        meters.counter("ledgerlens.model.tokens", "direction", "input").increment(Math.max(0, usage.getInputTokens()));
        meters.counter("ledgerlens.model.tokens", "direction", "output")
            .increment(Math.max(0, usage.getOutputTokens()));
    }

    public Map<String, String> traceFields() {
        var span = tracer.currentSpan();
        return span == null ? Map.of("traceId", FailureLog.currentId()) : Map.of("traceId", span.context().traceId(), "spanId", span.context().spanId());
    }

    public void record(BizEvent.Layer layer, String action, String outcome, Map<String, String> fields) {
        String traceId = fields == null ? null : fields.get("traceId"), spanId =
            fields == null ? null : fields.get("spanId");
        var span = tracer.currentSpan();
        if (span != null && (traceId == null || traceId.equals(span.context().traceId()))) {
            traceId = span.context().traceId();
            if (spanId == null) {
                spanId = span.context().spanId();
            }
        }
        if (traceId == null) {
            traceId = FailureLog.currentId();
        }
        var safeFields = new LinkedHashMap<String, String>();
        if (fields != null) {
            fields.forEach((key, value) -> {
                if (key != null && !key.equals("traceId") && !key.equals(
                    "spanId") && value != null && safeFields.size() < 48) {
                    safeFields.put(key, value.length() > 1000 ? value.substring(0, 1000) : value);
                }
            });
        }
        var event = new BizEvent(java.time.Instant.now(), layer, action, outcome, traceId, spanId, safeFields);
        meters.counter("ledgerlens.business", "layer", layer.name(), "action", action, "outcome", outcome).increment();
        var log = LOG.atInfo().addKeyValue("layer", layer.name()).addKeyValue("action", action)
            .addKeyValue("outcome", outcome).addKeyValue("traceId", traceId).addKeyValue("spanId", spanId);
        safeFields.forEach(log::addKeyValue);
        log.log("Business event traceId={}", traceId);
        for (var provider : providers) {
            try {
                provider.accept(event);
            } catch (RuntimeException ex) {
                try (var trace = FailureLog.bind(traceId)) {
                    FailureLog.warn(BizLogger.class, ex, "Business log provider failed");
                }
            }
        }
    }
}
