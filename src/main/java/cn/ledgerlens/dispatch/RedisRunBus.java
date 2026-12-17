package cn.ledgerlens.dispatch;

import cn.ledgerlens.observability.FailureLog;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 将事务提交后的队列和事件提示广播给其他副本。消息丢失时由数据库扫描恢复。
 */
@Component
@ConditionalOnProperty(name = "ledger.redis.notifications", havingValue = "true")
class RedisRunBus {
    private static final String CHANNEL = "ledgerlens.run.v1";
    private static final int MAX_KEYS = 512;
    private final Object pendingLock = new Object();
    private final Set<String> pending = new LinkedHashSet<>();
    private final RunSignals signals;
    private final ReactiveStringRedisTemplate redis;
    private Disposable subscription;

    RedisRunBus(RunSignals signals, ReactiveStringRedisTemplate redis) {
        this.signals = signals;
        this.redis = redis;
    }

    /** 订阅确认之前沿用原始轮询频率，连接中断时自动重试。 */
    @PostConstruct
    void listen() {
        subscription = Flux.defer(() -> redis.listenToChannelLater(CHANNEL)
                .doOnNext(stream -> signals.connected(true))
                .flatMapMany(stream -> stream))
            .doOnNext(message -> receive(message.getMessage()))
            .concatWith(Flux.error(new IllegalStateException("Run notification stream ended")))
            .doOnError(failure -> {
                signals.connected(false);
                FailureLog.warn(RedisRunBus.class, failure, "Run subscription unavailable, polling database");
            })
            .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(2)).maxBackoff(Duration.ofSeconds(30)))
            .subscribe();
    }

    private void receive(String batch) {
        for (String key : batch.split(",")) {
            signals.signal(key);
        }
    }

    /**
     * 本地消费者先收到通知，跨副本通知按键合并，避免为每个流式片段单独访问 Redis。
     *
     * @param event 已提交的任务变更
     */
    @TransactionalEventListener
    void committed(RunSignals.Changed event) {
        signals.signal(event.key());
        synchronized (pendingLock) {
            // 达到批次上限时，其他副本仍可通过定期扫描补读。
            if (pending.size() < MAX_KEYS) {
                pending.add(event.key());
            }
        }
    }

    /** 在提交事务之外批量投递提示，发布失败不影响业务写入。 */
    @Scheduled(fixedDelay = 100)
    void flush() {
        String batch;
        synchronized (pendingLock) {
            if (pending.isEmpty()) {
                return;
            }
            batch = String.join(",", pending);
            pending.clear();
        }
        redis.convertAndSend(CHANNEL, batch).timeout(Duration.ofSeconds(1))
            .doOnError(failure -> FailureLog.warn(RedisRunBus.class, failure,
                "Run notifications deferred to database scan"))
            .onErrorComplete().subscribe();
    }

    /** 停止订阅和重连定时器。 */
    @PreDestroy
    void stop() {
        subscription.dispose();
        signals.connected(false);
    }
}
