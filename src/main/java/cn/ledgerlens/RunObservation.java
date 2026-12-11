package cn.ledgerlens;

import cn.ledgerlens.observability.FailureLog;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * W3C trace 跨越 HTTP、数据库队列和线程池。只把运行 ID 放日志，指标标签保持有限基数。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class RunObservation {
    private static final Logger LOG = LoggerFactory.getLogger("ledgerlens.audit");
    private final Tracer tracer;
    private final MeterRegistry meters;
    private final List<Provider> sinks;

    RunObservation(Tracer tracer, MeterRegistry meters, List<Provider> sinks) {
        this.tracer = tracer;
        this.meters = meters;
        this.sinks = sinks;
    }

    public Parent current() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return new Parent(null, null, null);
        }
        var c = span.context();
        return new Parent(c.traceId(), c.spanId(), c.sampled());
    }

    public <T> T trace(Parent parent, UUID run, String phase, Supplier<T> fn) {
        var builder = tracer.spanBuilder().name("ledgerlens." + phase);
        if (parent != null && parent.traceId() != null && parent.spanId() != null) {
            builder.setParent(
                tracer.traceContextBuilder().traceId(parent.traceId()).spanId(parent.spanId()).sampled(parent.sampled())
                    .build());
        }
        Span span = builder.tag("ledgerlens.run", run.toString()).start();
        long start = System.nanoTime();
        String outcome = "ok";
        String previousRun = MDC.get("runId");
        try (var scope = tracer.withSpan(span); var trace = FailureLog.bind(span.context().traceId())) {
            MDC.put("runId", run.toString());
            try {
                return fn.get();
            } catch (RuntimeException | Error failure) {
                outcome = "error";
                span.tag("error.type", failure.getClass().getSimpleName());
                throw failure;
            } finally {
                record(new Phase("execution", phase, System.nanoTime() - start, run, outcome));
                LOG.atInfo().addKeyValue("spanId", span.context().spanId()).addKeyValue("runId", run)
                    .addKeyValue("outcome", outcome).log("Completed {} traceId={}", phase, span.context().traceId());
            }
        } finally {
            if (previousRun == null) {
                MDC.remove("runId");
            } else {
                MDC.put("runId", previousRun);
            }
            span.end();
        }
    }

    void record(Phase p) {
        meters.timer("ledgerlens.phase", "layer", p.layer(), "action", p.action(), "outcome", p.outcome())
            .record(p.nanos(), TimeUnit.NANOSECONDS);
        for (var sink : sinks) {
            try {
                sink.record(p);
            } catch (RuntimeException ex) {
                FailureLog.warn(RunObservation.class, ex, "Observation extension failed");
            }
        }
    }

    /**
     * 接收一次业务阶段的观测记录，供宿主接入自己的输出渠道。
     */
    public interface Provider {
        void record(Phase observation);
    }

    /**
     * 跨线程或数据库队列传递的父调用链标识和采样决定。
     */
    public record Parent(String traceId, String spanId, Boolean sampled) {
    }

    /**
     * 描述运行中某个业务阶段的耗时和结果。
     */
    public record Phase(String layer, String action, long nanos, UUID runId, String outcome) {
    }
}
