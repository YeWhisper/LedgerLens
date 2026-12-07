package cn.ledgerlens.research.execution;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger log = LoggerFactory.getLogger(Worker.class);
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
            Timer.Sample clock = Timer.start(metrics);
            String outcome = "error";
            try {
                var out = engine.execute(job);
                outcome = queue.finish(job, out) ? out.state() : "expired";
            } catch (RuntimeException e) {
                // 供应商异常文本可能包含原始请求。运行日志仅记录定位任务所需的信息。
                log.warn("Run {} attempt {} failed ({})", job.id(), job.attempt(), e.getClass().getSimpleName());
                queue.fail(job);
            } finally {
                clock.stop(metrics.timer("ledgerlens.execution", "outcome", outcome));
            }
        });
    }
}
