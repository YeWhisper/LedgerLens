package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 覆盖租户、会话及异步提取版本对记忆缓存的隔离。 */
class MemoryContextCacheTest {
    private final MemoryMapper mapper = mock(MemoryMapper.class);
    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    private final Caller caller = new Caller("tenant-a", "alice", Set.of(), "gateway");
    private final UUID session = UUID.randomUUID();

    private MemoryStore store(boolean enabled) {
        var settings = new MockEnvironment().withProperty("ledger.intelligence.redis-context", String.valueOf(enabled));
        return new MemoryStore(mapper, null, null, null, settings,
            new StaticListableBeanFactory().getBeanProvider(StringRedisTemplate.class), redis);
    }

    @Test
    void disabledCacheKeepsOriginalQueries() {
        store(false).load(caller, session, "提问");
        verify(mapper).revision("tenant-a", "alice", session);
        verify(mapper).summary("tenant-a", "alice", session);
        verify(mapper).profile("tenant-a", "alice");
        verifyNoInteractions(redis);
    }

    @Test
    @SuppressWarnings("unchecked")
    void revisionsInvalidateOnlyTheirOwnKeysAndTenantsStaySeparate() {
        var values = (ReactiveValueOperations<String, String>) mock(ReactiveValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var keys = new ArrayList<List<String>>();
        when(values.multiGet(anyList())).thenAnswer(call -> {
            keys.add(call.getArgument(0));
            return Mono.just(List.of("摘要", "{}"));
        });
        var original = new MemoryMapper.Revisions(8, 5, "risk=7");
        when(mapper.revisions(anyString(), anyString(), any())).thenReturn(original)
            .thenReturn(new MemoryMapper.Revisions(8, 6, "risk=7"))
            .thenReturn(new MemoryMapper.Revisions(8, 6, "risk=7,style=4")).thenReturn(original);
        var memory = store(true);
        memory.load(caller, session, "提问");
        memory.load(caller, session, "提问");
        memory.load(caller, session, "提问");
        memory.load(new Caller("tenant-b", "alice", Set.of(), "gateway"), session, "提问");
        memory.load(caller, UUID.randomUUID(), "提问");
        assertNotEquals(keys.get(0).get(0), keys.get(1).get(0));
        assertEquals(keys.get(0).get(1), keys.get(1).get(1));
        assertNotEquals(keys.get(1).get(1), keys.get(2).get(1));
        assertNotEquals(keys.get(0).get(1), keys.get(3).get(1));
        assertNotEquals(keys.get(0).get(0), keys.get(3).get(0));
        assertNotEquals(keys.get(0).get(0), keys.get(4).get(0));
        assertEquals(keys.get(0).get(1), keys.get(4).get(1));
        verify(mapper, never()).profile(anyString(), anyString());
        verify(mapper, never()).summary(anyString(), anyString(), any());
    }

    @Test
    void failedCacheReadFallsBackToTenantScopedRows() {
        when(mapper.revisions("tenant-a", "alice", session)).thenReturn(new MemoryMapper.Revisions(9, 8, "risk=4"));
        when(redis.opsForValue()).thenThrow(new IllegalStateException());
        when(mapper.summary("tenant-a", "alice", session)).thenReturn(Optional.of("摘要"));
        when(mapper.profile("tenant-a", "alice")).thenReturn(List.of(new MemoryMapper.FieldRow("risk", "稳健型")));
        var context = store(true).load(caller, session, "提问");
        assertEquals("摘要", context.summary());
        assertEquals("稳健型", context.profile().get("risk"));
    }
}
