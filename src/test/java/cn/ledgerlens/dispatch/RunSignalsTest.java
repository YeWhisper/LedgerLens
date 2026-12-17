package cn.ledgerlens.dispatch;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证通知合并、多个订阅者的独立游标以及原轮询路径。 */
class RunSignalsTest {
    @Test
    void disabledModeKeepsPollingWithoutPublishing() {
        var publisher = mock(ApplicationEventPublisher.class);
        var signals = new RunSignals(false, publisher);
        var watch = signals.watch(RunSignals.Queue.RESEARCH);
        signals.queued(RunSignals.Queue.RESEARCH);
        signals.appended(UUID.randomUUID());
        assertTrue(watch.due());
        assertTrue(watch.due());
        verifyNoInteractions(publisher);
    }

    @Test
    void queueHintDoesNotWakeUnrelatedWorkersAndDisconnectRestoresPolling() {
        var signals = new RunSignals(true, mock(ApplicationEventPublisher.class));
        var research = signals.watch(RunSignals.Queue.RESEARCH);
        var gateway = signals.watch(RunSignals.Queue.GATEWAY);
        signals.connected(true);
        assertTrue(research.due());
        assertTrue(gateway.due());
        signals.signal("RESEARCH");
        assertTrue(research.due());
        assertFalse(gateway.due());
        assertFalse(research.due());
        research.request();
        assertTrue(research.due());
        signals.connected(false);
        assertTrue(research.due());
        assertTrue(research.due());
    }

    @Test
    void committedFramesWakeEachSubscriberAndPublishOneHintPerBatch() {
        var signals = new RunSignals(true, mock(ApplicationEventPublisher.class));
        var redis = mock(ReactiveStringRedisTemplate.class);
        var bus = new RedisRunBus(signals, redis);
        UUID run = UUID.randomUUID();
        when(redis.convertAndSend(anyString(), anyString())).thenReturn(Mono.just(1L));
        signals.connected(true);
        var first = signals.watch(run);
        var second = signals.watch(run);
        assertTrue(first.due());
        assertTrue(second.due());
        bus.committed(new RunSignals.Changed(run.toString()));
        bus.committed(new RunSignals.Changed(run.toString()));
        assertTrue(first.due());
        assertFalse(first.due());
        assertTrue(second.due());
        bus.flush();
        bus.flush();
        verify(redis).convertAndSend("ledgerlens.run.v1", run.toString());
        first.close();
        signals.signal(run.toString());
        assertFalse(first.due());
        assertTrue(second.due());
        second.close();
    }
}
