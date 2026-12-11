package cn.ledgerlens.flow;

import cn.ledgerlens.observability.TraceTasks;
import cn.ledgerlens.observability.FailureLog;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import cn.ledgerlens.flow.strategy.StrategyRunner;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 根据工作流计划执行节点、续租和记录检查点，并在暂停或重试时衔接原来的进度。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class FlowEngine implements AutoCloseable {
    private final FlowStore store;
    private final List<Interceptor> interceptors;
    private final List<Resource> resources;
    private final ScheduledThreadPoolExecutor leases = new ScheduledThreadPoolExecutor(1,
        new CustomizableThreadFactory("ledger-flow-lease-"), new ThreadPoolExecutor.AbortPolicy());
    private final ThreadPoolExecutor workers =
        new ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
            new CustomizableThreadFactory("ledger-flow-node-"), (task, pool) -> {
                if (pool.isShutdown()) {
                    throw new RejectedExecutionException("Flow worker pool is closed");
                }
                task.run();
            });
    private final ThreadLocal<UUID> invoking = new ThreadLocal<>();

    public FlowEngine(FlowStore store, List<Interceptor> interceptors, List<Resource> resources) {
        leases.setRemoveOnCancelPolicy(true);
        this.store = store;
        this.interceptors = interceptors;
        this.resources = resources;
    }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
        leases.shutdownNow();
    }

    public Result execute(Context c, Plan plan, Invoker invoker) {
        notify(Hook.BEFORE_RUN, c, "");
        FlowStore.Lease lease = store.acquire(c, plan);
        if (lease.cached() != null) {
            return lease.cached();
        }
        UUID token = lease.token();
        var pulse = leases.scheduleWithFixedDelay(TraceTasks.capture(() -> {
            // 数据库短时断开后仍允许下一次续租。45 秒到期后所有写操作都要重新取得 token。
            try {
                store.heartbeat(c, token);
            } catch (org.springframework.dao.DataAccessException failure) {
                FailureLog.warn(FlowEngine.class, failure, "Workflow lease renewal failed");
            }
        }), 8, 8, TimeUnit.SECONDS);
        try {
            Result result;
            try (var mounted = new Mounted()) {
                notify(Hook.AFTER_IDENTITY, c, "");
                notify(Hook.BEFORE_MOUNT, c, "");
                for (Resource resource : resources) {
                    mounted.add(resource.mount(c, lease.plan()));
                }
                notify(Hook.AFTER_MOUNT, c, "");
                notify(Hook.BEFORE_STRATEGY, c, lease.plan().strategy().name());
                var ordinal = new AtomicInteger();
                var runner = new StrategyRunner(lease.plan(), (step, round, nodes, inputs, choices) -> {
                    store.startStep(c, token, step, ordinal.incrementAndGet(), nodes);
                    notify(Hook.BEFORE_STEP, c, step);
                    var resultMap = StrategyRunner.invoke(nodes, workers, node -> {
                        Reply cached = store.beginNode(c, token, step, node);
                        if (cached != null) {
                            return cached;
                        }
                        var call = new Call(c, node, step, round, inputs.get(node.id()), choices, hint(c, step));
                        notify(Hook.BEFORE_AGENT, c, node.id());
                        UUID prior = invoking.get();
                        invoking.set(token);
                        try {
                            Reply reply = Objects.requireNonNull(invoker.invoke(call), "Missing agent reply");
                            // 委派必须在写 checkpoint 前验证，否则一次错误会在每次恢复时命中同一错误结果。
                            if (!choices.isEmpty() && !(reply.done() && lease.plan()
                                .strategy() == Strategy.SUPERVISOR) && !choices.contains(reply.next())) {
                                throw new IllegalArgumentException("Invalid routing decision");
                            }
                            store.endNode(c, token, step, node, reply);
                            notify(Hook.AFTER_AGENT, c, node.id());
                            return reply;
                        } finally {
                            if (prior == null) {
                                invoking.remove();
                            } else {
                                invoking.set(prior);
                            }
                        }
                    });
                    store.endStep(c, token, step);
                    notify(Hook.AFTER_STEP, c, step);
                    return resultMap;
                });
                result = runner.run();
                notify(Hook.AFTER_STRATEGY, c, lease.plan().strategy().name());
            }
            notify(Hook.AFTER_RUN, c, result.status());
            store.finish(c, token, result);
            return result;
        } catch (PausedSignal e) {
            return new Result("PAUSED", "", Map.of());
        } catch (FlowStore.Lost e) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.CONFLICT, "FLOW_LEASE_LOST", e);
        } catch (RuntimeException e) {
            try {
                store.failed(c, token);
            } catch (FlowStore.Paused pause) {
                FailureLog.warn(FlowEngine.class, e, "Workflow paused while handling failed run {}", c.runId());
                return new Result("PAUSED", "", Map.of());
            } catch (FlowStore.Lost lost) {
                e.addSuppressed(lost);
                throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "FLOW_LEASE_LOST", e);
            } catch (RuntimeException updateFailure) {
                e.addSuppressed(updateFailure);
                throw e;
            }
            try {
                notify(Hook.ON_FAILURE, c, e.getClass().getSimpleName());
            } catch (RuntimeException hookFailure) {
                if (hookFailure != e) {
                    e.addSuppressed(hookFailure);
                }
            }
            throw e;
        } finally {
            pulse.cancel(false);
        }
    }

    /** 敏感工具请求挂起。暂停和迟到 worker 栅栏都在数据库事务中完成。 */
    public void pause(UUID id, String tenant, String user) {
        store.control(id, tenant, user, false);
    }

    /** 人工确认后恢复原运行，保留已完成 checkpoint 并让网关重新入队。 */
    public void resume(UUID id, String tenant, String user) {
        store.control(id, tenant, user, true);
    }

    /** 同样的策略执行器在内存中运行；运营试跑传入无副作用的 Invoker。 */
    public Result preview(Plan plan, Invoker invoker, Context context) {
        return new StrategyRunner(plan, (step, round, nodes, inputs, choices) -> StrategyRunner.invoke(nodes, workers,
            n -> invoker.invoke(new Call(context, n, step, round, inputs.get(n.id()), choices, "试跑 " + step)))).run();
    }

    private String hint(Context c, String step) {
        return "当前工作流步骤 " + step + "。已保存的任务列表 " + store.write(store.todos(c.runId()));
    }

    private void notify(Hook hook, Context c, String subject) {
        for (Interceptor observer : interceptors) {
            observer.on(hook, c, subject);
        }
    }

    public TodoTools todoTools(Call call) {
        UUID token = Objects.requireNonNull(invoking.get(), "Todo tools must be bound inside the invocation");
        return new TodoTools(store, call, token);
    }

    public MiddlewareBase todoMiddleware(Call call) {
        return new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                Function<ReasoningInput, Flux<AgentEvent>> next) {
                var messages = new ArrayList<>(input.messages());
                messages.add(Msg.builder().role(MsgRole.USER).name("task-state")
                    .content(TextBlock.builder().text(hint(call.context(), call.step())).build())
                    .metadata(Map.of(Msg.METADATA_SYNTHETIC, true)).build());
                return next.apply(new ReasoningInput(messages, input.tools(), input.options()));
            }
        };
    }

    /** 子流程 ID 由父任务和受信模板确定。重试同一挂载调用会复用子流程检查点。 */
    public WorkflowTool mount(Context parent, Plan plan, Invoker invoker) {
        return mount(parent, plan, invoker, id -> {
        });
    }

    public WorkflowTool mount(Context parent, Plan plan, Invoker invoker, java.util.function.Consumer<UUID> link) {
        return new WorkflowTool(parent, plan, invoker, link);
    }

    /**
     * 保存本次执行挂载的资源句柄，在执行结束时按挂载的逆序关闭。
     */
    private static final class Mounted implements AutoCloseable {
        final Deque<AutoCloseable> handles = new ArrayDeque<>();

        void add(AutoCloseable h) {
            handles.push(Objects.requireNonNull(h));
        }

        public void close() {
            IllegalStateException error = null;
            while (!handles.isEmpty()) {
                try {
                    handles.pop().close();
                } catch (Exception e) {
                    if (error == null) {
                        error = new IllegalStateException("Resource release failed", e);
                    } else {
                        error.addSuppressed(e);
                    }
                }
            }
            if (error != null) {
                throw error;
            }
        }
    }

    /**
     * 把子流程包装成父智能体可以调用的工具，并将该次调用绑定到父流程。
     */
    public final class WorkflowTool {
        private final Context parent;
        private final Plan plan;
        private final Invoker invoker;
        private final java.util.function.Consumer<UUID> link;

        WorkflowTool(Context p, Plan plan, Invoker i, java.util.function.Consumer<UUID> link) {
            this.parent = p;
            this.plan = plan;
            this.invoker = i;
            this.link = link;
        }

        @Tool(name = "run_workflow", description = "运行当前已授权的挂载工作流并返回结论")
        public String run(@ToolParam(name = "task", description = "子流程目的") String task) {
            if (task == null || task.isBlank() || task.length() > 4000) {
                throw new IllegalArgumentException("Invalid child task");
            }
            var id = UUID.nameUUIDFromBytes(
                (parent.runId() + "\n" + store.write(plan) + "\n" + task).getBytes(StandardCharsets.UTF_8));
            link.accept(id);
            var result = execute(new Context(id, parent.tenant(), parent.user(), task), plan, invoker);
            if (!"SUCCEEDED".equals(result.status())) {
                throw FlowStore.conflict("CHILD_" + result.status());
            }
            return result.text();
        }
    }
}
