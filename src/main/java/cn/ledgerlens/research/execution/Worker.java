package cn.ledgerlens.research.execution;

import cn.ledgerlens.observability.FailureLog;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定期从投研队列领取任务，驱动持仓检查并将成功或失败结果交还队列。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
@ConditionalOnProperty(name = "ledger.worker-enabled", havingValue = "true", matchIfMissing = true)
class Worker {
    private final WorkQueue queue;
    private final AgentEngine engine;
    private final MeterRegistry metrics;

    Worker(WorkQueue queue, AgentEngine engine, MeterRegistry metrics) {
        this.queue = queue;
        this.engine = engine;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${ledger.poll-ms:300}")
    void poll() {
        queue.claim().ifPresent(job -> {
            try (var trace = FailureLog.bind(job.id().toString().replace("-", ""))) {
                Timer.Sample clock = Timer.start(metrics);
                String outcome = "error";
                try {
                    var out = engine.execute(job);
                    outcome = queue.finish(job, out) ? out.state() : "expired";
                } catch (RuntimeException e) {
                    // 供应商异常文本可能包含原始请求。运行日志仅记录定位任务所需的信息。
                    FailureLog.warn(Worker.class, e, "Run {} attempt {} failed", job.id(), job.attempt());
                    queue.fail(job);
                } finally {
                    clock.stop(metrics.timer("ledgerlens.execution", "outcome", outcome));
                }
            }
        });
    }
}
