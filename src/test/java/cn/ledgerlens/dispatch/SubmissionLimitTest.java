package cn.ledgerlens.dispatch;

import cn.ledgerlens.shared.Problem;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 检查额外的提交频率限制不改变默认入口及 Redis 不可用时的数据库处理路径。 */
class SubmissionLimitTest {
    @Test
    void checkBoundaryAndRedisFailure() {
        var factory = new StaticListableBeanFactory();
        var redis = mock(ReactiveStringRedisTemplate.class);
        factory.addBean("redis", redis);
        var provider = factory.getBeanProvider(ReactiveStringRedisTemplate.class);
        new SubmissionLimit(provider, 0).check("bank");
        verifyNoInteractions(redis);

        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList()))
            .thenReturn(Flux.just(2L)).thenReturn(Flux.just(3L)).thenReturn(Flux.error(new IllegalStateException()));
        var limit = new SubmissionLimit(provider, 2);
        limit.check("bank");
        var failure = assertThrows(Problem.class, () -> limit.check("bank"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, failure.status());
        assertEquals("TENANT_SUBMISSION_LIMIT", failure.getMessage());
        assertDoesNotThrow(() -> limit.check("bank"));
    }
}
