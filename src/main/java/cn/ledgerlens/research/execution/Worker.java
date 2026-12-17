package cn.ledgerlens.research.execution;

import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.observability.FailureLog;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时任务 从投研队列领取任务，驱动持仓检查并将成功或失败结果交还队列。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
@ConditionalOnProperty(name = "ledger.worker-enabled", havingValue = "true", matchIfMissing = true)
class Worker {
    private final WorkQueue queue;
    private final RunSignals.Watch watch;
    private final AgentEngine engine;
    private final MeterRegistry metrics;

    Worker(WorkQueue queue, AgentEngine engine, MeterRegistry metrics, RunSignals signals) {
        this.watch = signals.watch(RunSignals.Queue.RESEARCH);
        this.queue = queue;
        this.engine = engine;
        this.metrics = metrics;
    }


    /**
     * 从投研队列领取任务，驱动持仓检查并将成功或失败结果交还队列。
     *
     * 默认每轮结束后等待 300 毫秒，启用通知后空闲轮次只检查本地标记。
     */
    @Scheduled(fixedDelayString = "${ledger.poll-ms:300}")
    void poll() {
        if (!watch.due()) {
            return;
        }
        queue.claim().ifPresent(job -> {
            watch.request();
            // 领取完任务存在就 执行任务
            try (var trace = FailureLog.bind(job.id().toString().replace("-", ""))) {
                // 开始计时
                Timer.Sample clock = Timer.start(metrics);
                String outcome = "error";
                try {
                    // 真正执行任务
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
