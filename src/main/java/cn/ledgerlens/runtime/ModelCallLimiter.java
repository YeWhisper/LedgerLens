package cn.ledgerlens.runtime;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import reactor.core.publisher.Flux;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 一个应用实例共享同一份模型调用额度。数据库查询、工具执行和等待人工审批都不占用额度。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class  ModelCallLimiter implements MiddlewareBase, MeterBinder {
    public static final int DEFAULT_LIMIT = 8;

    private final int limit;
    private final Semaphore permits;
    private final LongAdder rejected = new LongAdder();

    public ModelCallLimiter(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("ledger.model.max-concurrent-calls must be positive");
        }
        this.limit = limit;
        this.permits = new Semaphore(limit);
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext context, ModelCallInput input,
                                       Function<ModelCallInput, Flux<AgentEvent>> next) {
        return guard(() -> next.apply(input));
    }

    /** 在订阅模型流时获取额度，完成、出错或被取消时归还。 */
    public <T> Flux<T> guard(Supplier<Flux<T>> call) {
        return Flux.using(this::acquire, permit -> call.get(), Semaphore::release);
    }

    private Semaphore acquire() {
        if (permits.tryAcquire()) {
            return permits;
        }
        rejected.increment();
        throw new RejectedExecutionException("MODEL_CALL_CAPACITY_EXHAUSTED");
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("ledgerlens.model.calls.active", this, limiter -> limiter.limit - limiter.permits.availablePermits())
            .register(registry);
        FunctionCounter.builder("ledgerlens.model.calls.rejected", rejected, LongAdder::sum).register(registry);
    }
}
