package cn.ledgerlens.flow;

import java.util.*;
import java.util.regex.Pattern;

/** Plan 只声明编排。身份、模型与工具句柄均由实际调用方绑定。 */
public final class FlowTypes {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,63}");

    private FlowTypes() {
    }

    public enum Strategy {ONE_AGENT, PARALLEL, SEQUENTIAL, LOOP, MSG_HUB, DEBATE, GRAPH, ROUTING, SUPERVISOR}

    public enum Hook {
        BEFORE_RUN, AFTER_IDENTITY, BEFORE_MOUNT, AFTER_MOUNT, BEFORE_STRATEGY, BEFORE_STEP, BEFORE_AGENT, AFTER_AGENT,
        AFTER_STEP, AFTER_STRATEGY, ON_FAILURE, AFTER_RUN
    }

    @FunctionalInterface
    public interface Invoker {
        Reply invoke(Call call);
    }

    @FunctionalInterface
    public interface Interceptor {
        void on(Hook hook, Context ctx, String subject);
    }

    public interface Resource {
        AutoCloseable mount(Context ctx, Plan plan);
    }

    public record Context(UUID runId, String tenant, String user, String question) {
        public Context {
            Objects.requireNonNull(runId);
            if (tenant == null || tenant.isBlank() || user == null || user.isBlank() || question == null || question.isBlank())
                throw new IllegalArgumentException("Invalid flow context");
        }
    }

    public record Node(String id, String agent, String task, List<String> dependsOn) {
        public Node {
            if (id == null || !NAME.matcher(id).matches() || agent == null || !NAME.matcher(agent)
                .matches() || task == null || task.isBlank() || task.length() > 4000)
                throw new IllegalArgumentException("Invalid workflow node");
            dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            if (new HashSet<>(dependsOn).size() != dependsOn.size())
                throw new IllegalArgumentException("Duplicate dependency");
        }
    }

    public record Plan(Strategy strategy, List<Node> nodes, int rounds) {
        public Plan {
            Objects.requireNonNull(strategy);
            nodes = List.copyOf(nodes);
            if (nodes.isEmpty() || nodes.size() > 32 || rounds < 1 || rounds > 12)
                throw new IllegalArgumentException("Workflow limits exceeded");
            if (strategy == Strategy.ONE_AGENT && nodes.size() != 1)
                throw new IllegalArgumentException("ONE_AGENT needs exactly one node");
            if ((strategy == Strategy.ROUTING || strategy == Strategy.SUPERVISOR) && nodes.size() < 2)
                throw new IllegalArgumentException("A decision maker and a worker are required");
            if (strategy == Strategy.DEBATE && nodes.size() < 3)
                throw new IllegalArgumentException("Two debaters and a judge are required");
            if (!Set.of(Strategy.LOOP, Strategy.MSG_HUB, Strategy.DEBATE, Strategy.SUPERVISOR)
                .contains(strategy) && rounds != 1)
                throw new IllegalArgumentException("This strategy accepts one round");
            Map<String, Node> remaining = new LinkedHashMap<>();
            for (Node n : nodes) {
                if (remaining.put(n.id(), n) != null)
                    throw new IllegalArgumentException("Duplicate node id: " + n.id());
                if (strategy != Strategy.GRAPH && !n.dependsOn().isEmpty())
                    throw new IllegalArgumentException("dependsOn requires GRAPH");
            }
            // 一次 Kahn 消元同时识别循环和不存在的依赖；拒绝的图不会占用数据库租约。
            Set<String> done = new HashSet<>();
            while (!remaining.isEmpty()) {
                List<Node> ready = remaining.values().stream().filter(n -> done.containsAll(n.dependsOn())).toList();
                if (ready.isEmpty())
                    throw new IllegalArgumentException("Missing dependency or cycle");
                for (Node n : ready) {
                    remaining.remove(n.id());
                    done.add(n.id());
                }
            }
        }
    }

    public record Call(Context context, Node node, String step, int round, Map<String, String> upstream,
                       List<String> candidates, String todoHint) {
    }

    public record Reply(String text, String next, boolean done) {
        public Reply {
            if (text == null || text.length() > 32768)
                throw new IllegalArgumentException("Invalid node output");
            if (next != null && !next.isBlank() && !NAME.matcher(next).matches())
                throw new IllegalArgumentException("Invalid selected node");
        }
    }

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

