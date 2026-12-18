package cn.ledgerlens.ops.asset;

import cn.ledgerlens.ops.asset.AssetRegistry.Batch;
import cn.ledgerlens.shared.Problem;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

/**
 * 按租户和资产类型合并并发查询。Caffeine 保存已加载的配置，
 * loading 只记录尚未结束的查询，发布时可以撤销旧查询的写回资格。
 */
final class AssetCache {
    private static final int MAX_WEIGHT = 256;
    private static final int CHARS_PER_UNIT = 32 * 1024;
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(3);
    private final ConcurrentHashMap<Key, CompletableFuture<Batch>> loading = new ConcurrentHashMap<>();
    private final Cache<Key, Batch> cache = Caffeine.newBuilder()
        .maximumWeight(MAX_WEIGHT)
        .weigher((Key key, Batch batch) -> weight(batch))
        .expireAfter(Expiry.writing((Key key, Batch batch) -> remainingTtl(batch)))
        .build();

    /**
     * 命中时直接读本地快照。未命中时，第一个请求在自己的线程中查询数据库，
     * 其余请求等待同一个结果，避免在持有缓存锁时访问数据库。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param query 一次加载该租户同类型的所有发布版本
     * @return 当前有效的配置快照
     */
    Batch get(String tenant, String kind, Supplier<Batch> query) {
        Key key = new Key(tenant, kind);
        long deadline = System.nanoTime() + WAIT_NANOS;
        while (true) {
            Batch hit = cache.getIfPresent(key);
            if (hit != null) {
                return hit;
            }
            var mine = new CompletableFuture<Batch>();
            var running = loading.putIfAbsent(key, mine);
            if (running == null) {
                refresh(key, mine, query);
                running = mine;
            }
            Batch result = await(running, deadline);
            if (result != null) {
                return result;
            }
            // null 表示查询途中发生了发布。新一轮仍合并请求，连续发布不能无限延长等待。
            if (deadline - System.nanoTime() <= 0) {
                throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "ASSET_LOAD_TIMEOUT");
            }
        }
    }

    private void refresh(Key key, CompletableFuture<Batch> mine, Supplier<Batch> query) {
        try {
            // 首次检查和注册之间，上一批请求可能已经完成了加载。
            Batch hit = cache.getIfPresent(key);
            Batch result = hit == null ? query.get() : hit;
            loading.computeIfPresent(key, (k, current) -> {
                // 失效后可能已有另一批请求接手，迟到的旧查询不能写回或移除新任务。
                if (current != mine) {
                    return current;
                }
                if (hit == null && weight(result) <= MAX_WEIGHT) {
                    cache.put(k, result);
                }
                mine.complete(result);
                return null;
            });
        } catch (RuntimeException | Error failure) {
            loading.remove(key, mine);
            mine.completeExceptionally(failure);
            throw failure;
        }
    }

    /** 与写回使用同一个键的原子操作，同时删除快照并唤醒等待旧查询的请求。 */
    void invalidate(String tenant, String kind) {
        loading.compute(new Key(tenant, kind), (key, running) -> {
            cache.invalidate(key);
            if (running != null) {
                running.complete(null);
            }
            return null;
        });
    }

    /** 等待方超时或中断时只结束自身请求，其他请求可以继续等待原查询。 */
    private static Batch await(CompletableFuture<Batch> running, long deadline) {
        try {
            return running.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "ASSET_LOAD_INTERRUPTED", e);
        } catch (TimeoutException e) {
            throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "ASSET_LOAD_TIMEOUT", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("ASSET_LOAD_FAILED", e);
        }
    }

    /** 每批至少占一个单位，大配置按字符数向上取整。权重按原文估算，仅用于淘汰。 */
    private static int weight(Batch batch) {
        long units = (batch.characters() + CHARS_PER_UNIT - 1) / CHARS_PER_UNIT;
        return (int) Math.max(1, Math.min(units, MAX_WEIGHT + 1));
    }

    /** 从查询开始计算有效期，随机提前最多 200 毫秒过期，保留原有两秒上限。 */
    private static Duration remainingTtl(Batch batch) {
        long ttl = TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(1800, 2001));
        return Duration.ofNanos(Math.max(0, ttl - (System.nanoTime() - batch.loaded())));
    }

    /**
     * 与配置发布事件使用相同的失效范围。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     */
    private record Key(String tenant, String kind) {
    }
}
