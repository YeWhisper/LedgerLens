package cn.ledgerlens.flow;

import cn.ledgerlens.flow.graph.WorkflowGraph;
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
import io.agentscope.core.middleware.ActingInput;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
    private final boolean graphEnabled;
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
        this(store, interceptors, resources, true);
    }

    @Autowired
    public FlowEngine(FlowStore store, List<Interceptor> interceptors, List<Resource> resources,
        @Value("${ledger.flow.graph-enabled:true}") boolean graphEnabled) {
        leases.setRemoveOnCancelPolicy(true);
        this.store = store;
        this.graphEnabled = graphEnabled;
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
                if (!store.heartbeat(c, token)) {
                    // 周期任务抛出后不再调度。正在执行的调用仍须通过写入事务的双重校验。
                    throw new CancellationException("FLOW_LEASE_LOST");
                }
            } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException failure) {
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
                result = run(lease.plan(), new LiveExecution(c, lease, invoker));
                notify(Hook.AFTER_STRATEGY, c, lease.plan().strategy().name());
            }
            notify(Hook.AFTER_RUN, c, result.status());
            store.finish(c, token, result);
            return result;
        } catch (PausedSignal e) {
            return new Result("PAUSED", "", Map.of());
        } catch (FlowStore.Lost e) {
            throw new FlowStore.LeaseConflict("FLOW_LEASE_LOST", e);
        } catch (RuntimeException e) {
            try {
                store.failed(c, token);
            } catch (FlowStore.Paused pause) {
                FailureLog.warn(FlowEngine.class, e, "Workflow paused while handling failed run {}", c.runId());
                return new Result("PAUSED", "", Map.of());
            } catch (FlowStore.Lost lost) {
                e.addSuppressed(lost);
                throw new FlowStore.LeaseConflict("FLOW_LEASE_LOST", e);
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

    /** 运营试跑使用同一套编排规则，传入的模拟调用不读写正式检查点。 */
    public Result preview(Plan plan, Invoker invoker, Context context) {
        return run(plan, (step, round, node, upstream, choices) ->
            invoker.invoke(new Call(context, node, step, round, upstream, choices, "试跑 " + step)));
    }

    /** 每次运行只选择一个编排器。失败时交给原有重试流程，避免切换引擎后重复调用工具。 */
    private Result run(Plan plan, WorkflowExecution execution) {
        if (graphEnabled) {
            return WorkflowGraph.run(plan, execution, task -> workers.execute(TraceTasks.capture(task)));
        }
        return new StrategyRunner(plan, (step, round, nodes, inputs, choices) -> {
            execution.start(step, nodes);
            var replies = StrategyRunner.invoke(nodes, workers,
                node -> execution.invoke(step, round, node, inputs.get(node.id()), choices));
            execution.finish(step);
            return replies;
        }).run();
    }

    /** 一次正式运行独享的租约与步骤序号，供两种编排器共用。 */
    private final class LiveExecution implements WorkflowExecution {
        private final Context context;
        private final FlowStore.Lease lease;
        private final Invoker invoker;
        private final AtomicInteger ordinal = new AtomicInteger();

        LiveExecution(Context context, FlowStore.Lease lease, Invoker invoker) {
            this.context = context;
            this.lease = lease;
            this.invoker = invoker;
        }

        @Override
        public void start(String step, List<Node> nodes) {
            store.startStep(context, lease.token(), step, ordinal.incrementAndGet(), nodes);
            FlowEngine.this.notify(Hook.BEFORE_STEP, context, step);
        }

        @Override
        public Reply invoke(String step, int round, Node node, Map<String, String> upstream, List<String> choices) {
            UUID token = lease.token();
            Reply cached = store.beginNode(context, token, step, node);
            if (cached != null) {
                return cached;
            }
            var call = new Call(context, node, step, round, upstream, choices, hint(context, step));
            FlowEngine.this.notify(Hook.BEFORE_AGENT, context, node.id());
            UUID prior = invoking.get();
            invoking.set(token);
            try {
                Reply reply = Objects.requireNonNull(invoker.invoke(call), "Missing agent reply");
                // 写入检查点前校验委派目标，避免恢复时重复使用非法决定。
                boolean completed = reply.done() && lease.plan().strategy() == Strategy.SUPERVISOR;
                if (!choices.isEmpty() && !completed && !choices.contains(reply.next())) {
                    throw new IllegalArgumentException("Invalid routing decision");
                }
                store.endNode(context, token, step, node, reply);
                FlowEngine.this.notify(Hook.AFTER_AGENT, context, node.id());
                return reply;
            } finally {
                if (prior == null) {
                    invoking.remove();
                } else {
                    invoking.set(prior);
                }
            }
        }

        @Override
        public void finish(String step) {
            store.endStep(context, lease.token(), step);
            FlowEngine.this.notify(Hook.AFTER_STEP, context, step);
        }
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
        return executionMiddleware(call, true);
    }

    /** 每次发起工具调用前核验执行权，普通对话不附加待办提示。 */
    public MiddlewareBase executionMiddleware(Call call, boolean todo) {
        UUID token = Objects.requireNonNull(invoking.get(), "Middleware must be bound inside the invocation");
        return new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                Function<ActingInput, Flux<AgentEvent>> next) {
                return Flux.defer(() -> {
                    store.beforeTool(call.context(), token);
                    return next.apply(input);
                });
            }

            @Override
            public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                Function<ReasoningInput, Flux<AgentEvent>> next) {
                if (!todo) {
                    return next.apply(input);
                }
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
            var result = execute(new Context(id, parent.tenant(), parent.user(), task, parent.parentLease()), plan, invoker);
            if (!"SUCCEEDED".equals(result.status())) {
                throw FlowStore.conflict("CHILD_" + result.status());
            }
            return result.text();
        }
    }
}
