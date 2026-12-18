package cn.ledgerlens.dispatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 通过提交后的通知减少空查询。任务归属、租约和可读事件仍由数据库决定。
 */
@Component
public class RunSignals {
    private final boolean enabled;
    private final ApplicationEventPublisher publisher;
    private final Set<Watch> watches = new CopyOnWriteArraySet<>();
    private volatile boolean connected;

    public RunSignals(@Value("${ledger.redis.notifications:false}") boolean enabled, ApplicationEventPublisher publisher) {
        this.enabled = enabled;
        this.publisher = publisher;
    }

    /** 需要独立唤醒的任务队列。 */
    public enum Queue {
        /**
         * 研究队列
         */
        RESEARCH,
        /**
         * 网关队列
         */
        GATEWAY
    }

    /** 事务内发布的变更提示，只含队列名或任务编号。 */
    record Changed(String key) {
    }

    /**
     * 在入队事务内通知对应队列，事务回滚时忽略该通知。
     *
     * @param queue 已有新任务的队列
     */
    public void queued(Queue queue) {
        if (enabled) {
            publisher.publishEvent(new Changed(queue.name()));
        }
    }

    /**
     * 在网关事件写入事务中登记通知。
     *
     * @param run 产生新事件的任务编号
     */
    public void appended(UUID run) {
        if (enabled) {
            publisher.publishEvent(new Changed(run.toString()));
        }
    }

    /**
     * 为常驻的后台消费者创建独立的检查标记。
     *
     * @param queue 消费者所属队列
     * @return 随消费者存活的队列观察对象
     */
    public Watch watch(Queue queue) {
        return new Watch(queue.name());
    }

    /**
     * 为每个订阅者单独跟踪事件变化，同一任务的多个连接互不消费对方的通知。
     *
     * @param run 已通过权限校验的任务编号
     * @return 连接结束时需释放的观察对象
     */
    public Watch watch(UUID run) {
        return new Watch(run.toString());
    }

    void connected(boolean ready) {
        connected = ready;
    }

    void signal(String key) {
        for (var watch : watches) {
            if (watch.key.equals(key)) {
                watch.request();
            }
        }
    }

    /** 每个消费者独立合并突发通知。仅消费者线程读写下一次兜底检查的时间。 */
    public final class Watch implements AutoCloseable {
        private static final long RESCAN_NANOS = Duration.ofSeconds(2).toNanos();
        private final AtomicBoolean requested = new AtomicBoolean(true);
        private final String key;
        private long nextScan;

        private Watch(String key) {
            this.key = key;
            if (enabled) {
                watches.add(this);
            }
        }

        /**
         * 在查库前消耗通知，查询期间收到的新通知留给下一轮。
         *
         * @return 首次读取、收到通知、兜底到期或 Redis 不可用时允许查库
         */
        public boolean due() {
            if (!connected) {
                return true;
            }
            long now = System.nanoTime();
            // 仍有未处理的通知，不允许查库
            if (!requested.getAndSet(false) && now - nextScan < 0) {
                return false;
            }
            nextScan = now + RESCAN_NANOS;
            return true;
        }

        /** 已领取任务或仍有事件积压时，下一轮继续读取。 */
        public void request() {
            requested.set(true);
        }

        /** 释放已断开的订阅，避免长期保留任务标识。 */
        @Override
        public void close() {
            watches.remove(this);
        }
    }
}
