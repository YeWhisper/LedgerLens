package cn.ledgerlens.flow;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Plan 只声明编排。身份、模型与工具句柄均由实际调用方绑定。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class FlowTypes {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,63}");

    private FlowTypes() {
    }

    /**
     * 决定流程如何选择节点、安排执行顺序以及结束迭代。
     */
    public enum Strategy {ONE_AGENT, PARALLEL, SEQUENTIAL, LOOP, MSG_HUB, DEBATE, GRAPH, ROUTING, SUPERVISOR}

    /**
     * 标记拦截器可以观察的流程生命周期阶段。
     */
    public enum Hook {
        BEFORE_RUN, AFTER_IDENTITY, BEFORE_MOUNT, AFTER_MOUNT, BEFORE_STRATEGY, BEFORE_STEP, BEFORE_AGENT, AFTER_AGENT,
        AFTER_STEP, AFTER_STRATEGY, ON_FAILURE, AFTER_RUN
    }

    /**
     * 节点执行入口，接收上下文和任务并返回智能体答复。
     */
    @FunctionalInterface
    public interface Invoker {
        Reply invoke(Call call);
    }

    /**
     * 接收流程生命周期通知，供宿主记录或检查指定阶段。
     */
    @FunctionalInterface
    public interface Interceptor {
        void on(Hook hook, Context ctx, String subject);
    }

    /**
     * 为一次流程执行挂载资源，并将释放句柄交给引擎。
     */
    public interface Resource {
        AutoCloseable mount(Context ctx, Plan plan);
    }

    /** 在流程的短事务内锁定上层任务，心跳时同时延长其租约。 */
    @FunctionalInterface
    public interface ParentLease {
        boolean check(boolean renew);
    }

    /** 上层租约只由执行者绑定，独立流程和试跑无需上层任务。 */
    public record Context(UUID runId, String tenant, String user, String question,
                          @com.fasterxml.jackson.annotation.JsonIgnore ParentLease parentLease) {
        public Context(UUID runId, String tenant, String user, String question) {
            this(runId, tenant, user, question, null);
        }

        public Context {
            Objects.requireNonNull(runId);
            if (tenant == null || tenant.isBlank() || user == null || user.isBlank() || question == null || question.isBlank()) {
                throw new IllegalArgumentException("Invalid flow context");
            }
        }
    }

    /**
     * 定义一个节点要调用的智能体、执行的任务和依赖的前置节点。
     */
    public record Node(String id, String agent, String task, List<String> dependsOn) {
        public Node {
            if (id == null || !NAME.matcher(id).matches() || agent == null || !NAME.matcher(agent)
                .matches() || task == null || task.isBlank() || task.length() > 4000) {
                throw new IllegalArgumentException("Invalid workflow node");
            }
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            if (new HashSet<>(dependsOn).size() != dependsOn.size()) {
                throw new IllegalArgumentException("Duplicate dependency");
            }
        }
    }

    /**
     * 保存经校验的编排策略、节点及轮数，供运行和恢复共用。
     *
     * @param strategy 决定节点的执行顺序、并行关系或委派规则
     * @param nodes 运营端声明的节点列表，串行时按此顺序执行，并行时按此顺序汇总
     * @param rounds 最大执行轮数，单轮策略固定为 1
     */
    public record Plan(Strategy strategy, List<Node> nodes, int rounds) {
        public Plan {
            Objects.requireNonNull(strategy);
            nodes = List.copyOf(nodes);
            if (nodes.isEmpty() || nodes.size() > 32 || rounds < 1 || rounds > 12) {
                throw new IllegalArgumentException("Workflow limits exceeded");
            }
            if (strategy == Strategy.ONE_AGENT && nodes.size() != 1) {
                throw new IllegalArgumentException("ONE_AGENT needs exactly one node");
            }
            if ((strategy == Strategy.ROUTING || strategy == Strategy.SUPERVISOR) && nodes.size() < 2) {
                throw new IllegalArgumentException("A decision maker and a worker are required");
            }
            if (strategy == Strategy.DEBATE && nodes.size() < 3) {
                throw new IllegalArgumentException("Two debaters and a judge are required");
            }
            if (!Set.of(Strategy.LOOP, Strategy.MSG_HUB, Strategy.DEBATE, Strategy.SUPERVISOR)
                .contains(strategy) && rounds != 1) {
                throw new IllegalArgumentException("This strategy accepts one round");
            }
            Set<String> names = new HashSet<>();
            for (Node n : nodes) {
                if (!names.add(n.id())) {
                    throw new IllegalArgumentException("Duplicate node id: " + n.id());
                }
                if (strategy != Strategy.GRAPH && !n.dependsOn().isEmpty()) {
                    throw new IllegalArgumentException("dependsOn requires GRAPH");
                }
            }
            if (strategy == Strategy.GRAPH) {
                // 入队前拒绝缺失依赖和环，建图时也按相同规则划分并行步骤。
                dependencyLayers(nodes);
            }
        }

        /**
         * 按依赖分层，同一层内保持配置顺序。整层结束后才能进入下一层，
         * 保证新旧编排器使用相同的 layer-N 检查点和汇总顺序。
         *
         * @param nodes 计划中的节点，允许后继先于前驱声明
         * @return 每层可同时执行的节点
         */
        public static List<List<Node>> dependencyLayers(List<Node> nodes) {
            List<List<Node>> layers = new ArrayList<>();
            List<Node> remaining = new ArrayList<>(nodes);
            Set<String> done = new HashSet<>();
            while (!remaining.isEmpty()) {
                List<Node> ready = remaining.stream().filter(n -> done.containsAll(n.dependsOn())).toList();
                if (ready.isEmpty()) {
                    throw new IllegalArgumentException("Missing dependency or cycle");
                }
                layers.add(ready);
                ready.forEach(node -> done.add(node.id()));
                remaining.removeAll(ready);
            }
            return List.copyOf(layers);
        }
    }

    /**
     * 描述本次节点调用的轮次、上游输出和可选后继。
     */
    public record Call(Context context, Node node, String step, int round, Map<String, String> upstream,
                       List<String> candidates, String todoHint) {
    }

    /**
     * 保存节点答复，以及路由或循环策略需要的下一节点和结束标记。
     */
    public record Reply(String text, String next, boolean done) {
        public Reply {
            if (text == null || text.length() > 32768) {
                throw new IllegalArgumentException("Invalid node output");
            }
            if (next != null && !next.isBlank() && !NAME.matcher(next).matches()) {
                throw new IllegalArgumentException("Invalid selected node");
            }
        }
    }

    /**
     * 汇总一次流程的状态、答复正文及各节点输出。
     */
    public record Result(String status, String text, Map<String, String> outputs) {
    }

    /** detail 只保存阶段说明或节点标识；正文及模型回复受 workflow 状态查询权限保护。 */
    public record Signal(UUID runId, String tenant, String user, String phase, String node, String detail) {
    }

    /** 工具等待人工确认时从节点调用栈向外传递；FlowEngine 只转换为 PAUSED，不把它当业务失败。 */
    public static final class PausedSignal extends RuntimeException {
        public PausedSignal() {
            super(null, null, false, false);
        }
    }
}

