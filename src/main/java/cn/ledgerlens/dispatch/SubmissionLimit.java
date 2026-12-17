package cn.ledgerlens.dispatch;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.shared.Problem;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 按租户统计投研和网关提交请求，所有实例共享从首次请求起算的 60 秒窗口。
 */
@Component
public class SubmissionLimit {
    private static final RedisScript<Long> COUNT = RedisScript.of("""
        local count = redis.call('INCR', KEYS[1])
        if count == 1 then
            redis.call('EXPIRE', KEYS[1], 60)
        end
        return count
        """, Long.class);
    private final ObjectProvider<ReactiveStringRedisTemplate> redis;
    private final int perMinute;

    public SubmissionLimit(ObjectProvider<ReactiveStringRedisTemplate> redis,
        @Value("${ledger.redis.submissions-per-minute:0}") int perMinute) {
        this.redis = redis;
        this.perMinute = perMinute;
    }

    /**
     * 在入队事务之外检查提交频率。Redis 故障时继续执行原有的数据库队列配额检查。
     *
     * @param tenant 从认证身份取得的租户标识
     * @throws Problem 当前租户超过已配置的提交频率时返回 HTTP 429
     */
    public void check(String tenant) {
        if (perMinute <= 0) {
            return;
        }
        String key = "ledger:submissions:" + UUID.nameUUIDFromBytes(tenant.getBytes(StandardCharsets.UTF_8));
        Long count;
        try {
            count = redis.getObject().execute(COUNT, List.of(key)).single().block(Duration.ofMillis(250));
        } catch (RuntimeException failure) {
            FailureLog.warn(SubmissionLimit.class, failure, "Submission counter unavailable, using queue limits");
            return;
        }
        if (count != null && count > perMinute) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_SUBMISSION_LIMIT");
        }
    }
}
