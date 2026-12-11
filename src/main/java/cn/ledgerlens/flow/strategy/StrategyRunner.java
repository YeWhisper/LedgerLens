package cn.ledgerlens.flow.strategy;

import cn.ledgerlens.observability.TraceTasks;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import static cn.ledgerlens.flow.FlowTypes.*;

/**
 * 根据工作流策略安排节点批次，并把上一批输出传给后续节点。
 * 每一个 batch 对应一个一级 Todo，同一批并发节点各有自己的持久化 checkpoint。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class StrategyRunner {
    private final Plan plan;
    private final Steps steps;
    private final LinkedHashMap<String, String> history = new LinkedHashMap<>();
    private String last = "";

    public StrategyRunner(Plan plan, Steps steps) {
        this.plan = plan;
        this.steps = steps;
    }

    public static Map<String, Reply> invoke(List<Node> nodes, Executor executor, java.util.function.Function<Node, Reply> fn) {
        if (nodes.size() == 1) {
            return Map.of(nodes.get(0).id(), fn.apply(nodes.get(0)));
        }
        var tasks = new LinkedHashMap<String, CompletableFuture<Reply>>();
        // 即使一个子任务失败，也等待同批已提交的子任务落盘，随后统一释放本轮租约。
        try {
            for (Node n : nodes) {
                tasks.put(n.id(), CompletableFuture.supplyAsync(() -> fn.apply(n), task -> executor.execute(TraceTasks.capture(task))));
            }
        } catch (RuntimeException | Error submitFailure) {
            try {
                CompletableFuture.allOf(tasks.values().toArray(CompletableFuture[]::new)).join();
            } catch (CompletionException taskFailure) {
                submitFailure.addSuppressed(taskFailure);
            }
            throw submitFailure;
        }
        try {
            CompletableFuture.allOf(tasks.values().toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw failure;
        }
        Map<String, Reply> replies = new LinkedHashMap<>();
        tasks.forEach((id, t) -> replies.put(id, t.join()));
        return replies;
    }

    public Result run() {
        List<Node> nodes = plan.nodes();
        switch (plan.strategy()) {
            case ONE_AGENT, SEQUENTIAL -> {
                for (Node n : nodes) {
                    one(n.id(), 1, n, history, List.of());
                }
            }
            case PARALLEL -> together("parallel", 1, nodes, Map.of());
            case LOOP -> {
                for (int r = 1; r <= plan.rounds(); r++) {
                    Reply reply = null;
                    for (Node n : nodes) {
                        reply = one("loop-" + r + "-" + n.id(), r, n, history, List.of());
                    }
                    if (reply.done()) {
                        break;
                    }
                }
            }
            case MSG_HUB -> {
                for (int r = 1; r <= plan.rounds(); r++) {
                    // 每条消息广播给后续参与者；加上轮次保存多轮历史，避免覆盖上一轮消息。
                    for (Node n : nodes) {
                        Reply reply = one("hub-" + r + "-" + n.id(), r, n, history, List.of());
                        history.put("message." + r + "." + n.id(), reply.text());
                    }
                }
            }
            case DEBATE -> {
                Node judge = nodes.get(nodes.size() - 1);
                for (int r = 1; r <= plan.rounds(); r++) {
                    Map<String, Reply> round = together("debate-" + r, r, nodes.subList(0, nodes.size() - 1), history);
                    for (var e : round.entrySet()) {
                        history.put("argument." + r + "." + e.getKey(), e.getValue().text());
                    }
                }
                one("judgment", plan.rounds(), judge, history, List.of());
            }
            case GRAPH -> graph();
            case ROUTING -> decide(false);
            case SUPERVISOR -> decide(true);
        }
        return new Result("SUCCEEDED", last, Collections.unmodifiableMap(new LinkedHashMap<>(history)));
    }

    private void decide(boolean supervisor) {
        Node manager = plan.nodes().get(0);
        List<Node> workers = plan.nodes().subList(1, plan.nodes().size());
        List<String> ids = workers.stream().map(Node::id).toList();
        for (int r = 1; r <= plan.rounds(); r++) {
            Reply decision = one("decision-" + r, r, manager, history, ids);
            if (decision.done() && supervisor) {
                return;
            }
            Node selected = workers.stream().filter(n -> n.id().equals(decision.next())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Decision must name an allowed worker"));
            one("delegate-" + r, r, selected, history, List.of());
            if (!supervisor) {
                return;
            }
        }
        if (supervisor) {
            // 达到委派预算后，仅给主管一次收束答复机会；不再接受新的委派。
            one("supervisor-final", plan.rounds() + 1, manager, history, List.of());
        }
    }

    private void graph() {
        var pending = new ArrayList<>(plan.nodes());
        int layer = 0;
        while (!pending.isEmpty()) {
            List<Node> ready = pending.stream().filter(n -> history.keySet().containsAll(n.dependsOn())).toList();
            if (ready.isEmpty()) {
                throw new IllegalStateException("No runnable DAG node");
            }
            Map<String, Map<String, String>> inputs = new LinkedHashMap<>();
            for (Node n : ready) {
                var deps = new LinkedHashMap<String, String>();
                for (String name : n.dependsOn()) {
                    deps.put(name, history.get(name));
                }
                inputs.put(n.id(), deps);
            }
            collect(steps.batch("layer-" + (++layer), layer, ready, inputs, List.of()));
            pending.removeAll(ready);
        }
    }

    private Reply one(String step, int round, Node node, Map<String, String> context, List<String> choices) {
        var result = steps.batch(step, round, List.of(node), Map.of(node.id(), Map.copyOf(context)), choices);
        collect(result);
        return result.get(node.id());
    }

    private Map<String, Reply> together(String step, int round, List<Node> nodes, Map<String, String> shared) {
        Map<String, Map<String, String>> inputs = new LinkedHashMap<>();
        Map<String, String> snapshot = Map.copyOf(shared);
        for (Node n : nodes) {
            inputs.put(n.id(), snapshot);
        }
        var result = steps.batch(step, round, nodes, inputs, List.of());
        collect(result);
        return result;
    }

    private void collect(Map<String, Reply> replies) {
        for (var e : replies.entrySet()) {
            history.put(e.getKey(), e.getValue().text());
            last = e.getValue().text();
        }
        if (replies.size() > 1) {
            last = String.join("\n", replies.values().stream().map(Reply::text).toList());
        }
    }

    /**
     * 将策略选出的节点批次交给执行器，允许正式运行和预演共用调度逻辑。
     */
    public interface Steps {
        Map<String, Reply> batch(String name, int round, List<Node> nodes, Map<String, Map<String, String>> inputs,
            List<String> choices);
    }
}
