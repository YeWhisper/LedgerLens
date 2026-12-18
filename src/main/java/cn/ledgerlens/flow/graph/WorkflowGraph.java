package cn.ledgerlens.flow.graph;

import cn.ledgerlens.flow.FlowTypes.Node;
import cn.ledgerlens.flow.FlowTypes.Plan;
import cn.ledgerlens.flow.FlowTypes.Result;
import cn.ledgerlens.flow.FlowTypes.Strategy;
import cn.ledgerlens.flow.WorkflowExecution;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 将运营端发布的计划转换成 Spring AI Alibaba Graph。每次运行独立建图，
 * 避免把绑定了租约、用户身份或试跑回调的节点复用给其他任务。
 */
public final class WorkflowGraph {
    /** 计划允许 32 个节点、12 轮，此外还要容纳起止、换轮和汇合节点。 */
    private static final int MAX_GRAPH_STEPS = 512;
    private final StateGraph graph = new StateGraph();
    private final Plan plan;
    private final GraphSteps steps;

    private WorkflowGraph(Plan plan, WorkflowExecution execution) {
        this.plan = plan;
        this.steps = new GraphSteps(graph, plan.strategy(), execution);
    }

    /**
     * 使用相同的节点和边执行正式任务或运营试跑。
     *
     * @param plan 已校验的工作流计划
     * @param execution 正式任务的检查点与智能体调用，或试跑的模拟回复
     * @param workers 传递链路上下文的有界节点线程池
     * @return 最后一步的答复和按执行顺序汇总的节点输出
     */
    public static Result run(Plan plan, WorkflowExecution execution, Executor workers) {
        WorkflowGraph workflow = new WorkflowGraph(plan, execution);
        CompiledGraph compiled;
        try {
            compiled = workflow.compile();
        } catch (GraphStateException e) {
            throw new IllegalArgumentException("INVALID_WORKFLOW_GRAPH", e);
        }
        var config = RunnableConfig.builder().defaultParallelExecutor(workers).build();
        var last = compiled.stream(Map.of(), config).blockLast();
        // Graph 达到步数上限会提前结束流，不能把部分输出写成成功结果。
        if (last == null || !last.isEND()) {
            throw new IllegalStateException("INCOMPLETE_WORKFLOW_GRAPH");
        }
        return workflow.steps.result();
    }

    private CompiledGraph compile() throws GraphStateException {
        switch (plan.strategy()) {
            case ONE_AGENT, SEQUENTIAL -> sequence();
            case PARALLEL -> {
                String join = steps.addBatch(START, "parallel", 1, plan.nodes());
                graph.addEdge(join, END);
            }
            case GRAPH -> dependencyGraph();
            case LOOP, MSG_HUB -> repeat();
            case DEBATE -> debate();
            case ROUTING, SUPERVISOR -> delegate();
        }
        // 禁用框架的内存检查点，恢复时只认 FlowStore 中通过租约校验的回复。
        return graph.compile(CompileConfig.builder().recursionLimit(MAX_GRAPH_STEPS)
            .saverConfig(new SaverConfig()).build());
    }

    /** 串行任务按配置顺序连接，例如 START → 读取持仓 → 复核风险 → END。 */
    private void sequence() throws GraphStateException {
        String previous = START;
        for (Node node : plan.nodes()) {
            // node_async 把同步业务调用适配成 Graph 节点。是否并行取决于边怎样连接。
            graph.addNode(node.id(), node_async(state -> {
                steps.one(node.id(), 1, node, List.of());
                // 答复已保存在本次运行的历史中，串行步骤无需额外更新图的控制状态。
                return Map.of();
            }));
            graph.addEdge(previous, node.id());
            previous = node.id();
        }
        graph.addEdge(previous, END);
    }

    /** 每一层先并行执行，再汇合。跨层取数时只传入 dependsOn 声明的结果。 */
    private void dependencyGraph() throws GraphStateException {
        String previous = START;
        int layer = 0;
        for (List<Node> nodes : Plan.dependencyLayers(plan.nodes())) {
            layer++;
            previous = steps.addBatch(previous, "layer-" + layer, layer, nodes);
        }
        graph.addEdge(previous, END);
    }

    /** 循环仅由每轮最后一个节点决定是否提前结束，消息广播则跑满指定轮数。 */
    private void repeat() throws GraphStateException {
        boolean broadcast = plan.strategy() == Strategy.MSG_HUB;
        String first = plan.nodes().get(0).id();
        String previous = START;
        for (Node node : plan.nodes()) {
            graph.addNode(node.id(), node_async(state -> {
                int round = state.value("round", 1);
                String step = (broadcast ? "hub-" : "loop-") + round + "-" + node.id();
                var reply = steps.one(step, round, node, List.of());
                if (broadcast) {
                    steps.remember("message." + round + "." + node.id(), reply.text());
                }
                return Map.of("done", reply.done());
            }));
            graph.addEdge(previous, node.id());
            previous = node.id();
        }
        graph.addConditionalEdges(previous, edge_async(state -> {
            boolean finished = !broadcast && state.value("done", false);
            return finished || state.value("round", 1) >= plan.rounds() ? "stop" : "repeat";
        }), Map.of("stop", END, "repeat", "next:round"));
        graph.addNode("next:round", node_async(state -> Map.of("round", state.value("round", 1) + 1)));
        graph.addEdge("next:round", first);
    }

    /** 每轮辩手同时发言，下一轮才能看到本轮其他人的观点，最后由裁判汇总。 */
    private void debate() throws GraphStateException {
        int last = plan.nodes().size() - 1;
        Node judge = plan.nodes().get(last);
        List<Node> speakers = plan.nodes().subList(0, last);
        String previous = START;
        for (int round = 1; round <= plan.rounds(); round++) {
            previous = steps.addBatch(previous, "debate-" + round, round, speakers);
        }
        graph.addNode("judgment", node_async(state -> {
            steps.one("judgment", 1, judge, List.of());
            return Map.of();
        }));
        graph.addEdge(previous, "judgment").addEdge("judgment", END);
    }

    /** 普通路由只选一次。主管可以继续委派，达到轮数上限后只能汇总，不能再派任务。 */
    private void delegate() throws GraphStateException {
        boolean supervisor = plan.strategy() == Strategy.SUPERVISOR;
        Node manager = plan.nodes().get(0);
        List<Node> workers = plan.nodes().subList(1, plan.nodes().size());
        List<String> choices = workers.stream().map(Node::id).toList();
        Map<String, String> destinations = new LinkedHashMap<>();
        // 先把计划中的候选人注册为分支，决策结果只能选择其中一个节点。
        for (Node worker : workers) {
            String target = "worker:" + worker.id();
            destinations.put(worker.id(), target);
            graph.addNode(target, node_async(state -> {
                int round = state.value("round", 1);
                steps.one("delegate-" + round, round, worker, List.of());
                return Map.of();
            }));
            if (supervisor) {
                graph.addConditionalEdges(target, edge_async(state ->
                    state.value("round", 1) < plan.rounds() ? "continue" : "finish"),
                    Map.of("continue", "decision", "finish", "supervisor-final"));
            } else {
                graph.addEdge(target, END);
            }
        }
        if (supervisor) {
            destinations.put(END, END);
            graph.addNode("supervisor-final", node_async(state -> {
                steps.one("supervisor-final", plan.rounds() + 1, manager, List.of());
                return Map.of();
            }));
            graph.addEdge("supervisor-final", END);
        }
        // 虽然后注册决策节点，START 指向它，因此每次都由主管先决定下一步。
        graph.addNode("decision", node_async(state -> {
            int round = state.value("round", 0) + 1;
            var reply = steps.one("decision-" + round, round, manager, choices);
            if (supervisor && reply.done()) {
                return Map.of("target", END, "round", round);
            }
            if (reply.next() == null || !choices.contains(reply.next())) {
                throw new IllegalArgumentException("Decision must name an allowed worker");
            }
            return Map.of("target", reply.next(), "round", round);
        }));
        graph.addEdge(START, "decision");
        graph.addConditionalEdges("decision", edge_async(state -> state.<String>value("target").orElseThrow()),
            destinations);
    }
}
