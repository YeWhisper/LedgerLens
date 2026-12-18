package cn.ledgerlens.flow.graph;

import cn.ledgerlens.flow.FlowTypes.Node;
import cn.ledgerlens.flow.FlowTypes.Reply;
import cn.ledgerlens.flow.FlowTypes.Result;
import cn.ledgerlens.flow.FlowTypes.Strategy;
import cn.ledgerlens.flow.WorkflowExecution;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 管理单次运行的节点输入与答复。完整历史仅在串行节点或汇合点更新，
 * 避免每次 Graph 复制状态都重复序列化多轮金融原文。
 */
final class GraphSteps {
    private final StateGraph graph;
    private final Strategy strategy;
    private final WorkflowExecution execution;
    private final Map<String, String> history = new LinkedHashMap<>();
    private String last = "";

    GraphSteps(StateGraph graph, Strategy strategy, WorkflowExecution execution) {
        this.graph = graph;
        this.strategy = strategy;
        this.execution = execution;
    }

    /** 单节点步骤在同一次调用中完成检查点创建、执行和结果写回。 */
    Reply one(String step, int round, Node node, List<String> choices) {
        execution.start(step, List.of(node));
        Reply reply = execution.invoke(step, round, node, inputs(node), choices);
        execution.finish(step);
        remember(node.id(), reply.text());
        last = reply.text();
        return reply;
    }

    /**
     * 在图上建立“开始步骤 → 多条并行分支 → 汇合”结构，分支调度由 Graph 完成。
     * 内部节点名使用冒号，与运营端允许的节点名称隔离。
     *
     * @param previous 前一步的出口
     * @param step 与旧执行器一致的持久化步骤名
     * @param round 当前层号或辩论轮次
     * @param nodes 本步骤同时执行的节点
     * @return 本步骤的出口，供后续步骤连接
     * @throws GraphStateException 图中存在无效的节点或边
     */
    String addBatch(String previous, String step, int round, List<Node> nodes) throws GraphStateException {
        // 仅有一个节点的依赖层无需分叉和汇合，仍须沿用原来的层号。
        if (nodes.size() == 1) {
            graph.addNode(step, node_async(state -> {
                one(step, round, nodes.get(0), List.of());
                return Map.of();
            }));
            graph.addEdge(previous, step);
            return step;
        }
        String start = "start:" + step;
        String join = "join:" + step;
        graph.addNode(start, node_async(state -> {
            execution.start(step, nodes);
            return Map.of();
        }));
        graph.addEdge(previous, start);

        // 框架会包装并记录异步异常。汇合时再抛出原始异常，让暂停、丢失租约等信号保持原类型。
        var failure = new AtomicReference<RuntimeException>();
        for (Node node : nodes) {
            String branch = step + ":" + node.id();
            graph.addNode(branch, node_async(state -> {
                try {
                    var reply = execution.invoke(step, round, node, inputs(node), List.of());
                    return Map.of(outputKey(node), reply.text());
                } catch (RuntimeException e) {
                    if (!failure.compareAndSet(null, e) && failure.get() != e) {
                        failure.get().addSuppressed(e);
                    }
                    return Map.of();
                }
            }));
            graph.addEdge(start, branch).addEdge(branch, join);
        }
        graph.addNode(join, node_async(state -> {
            if (failure.get() != null) {
                throw failure.get();
            }
            var cleanup = collect(state, nodes, round);
            execution.finish(step);
            return cleanup;
        }));
        return join;
    }

    /** 依赖图只开放指定前驱的答复，辩手只能读取上一轮汇合后的历史。 */
    private Map<String, String> inputs(Node node) {
        if (strategy != Strategy.GRAPH) {
            return Map.copyOf(history);
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        for (String dependency : node.dependsOn()) {
            inputs.put(dependency, history.get(dependency));
        }
        return Collections.unmodifiableMap(inputs);
    }

    /** 各分支写入独立的状态键，汇总顺序由计划决定，不随线程完成顺序变化。 */
    private Map<String, Object> collect(OverAllState state, List<Node> nodes, int round) {
        Map<String, Object> cleanup = new LinkedHashMap<>();
        StringJoiner combined = new StringJoiner("\n");
        for (Node node : nodes) {
            String text = state.<String>value(outputKey(node)).orElseThrow();
            remember(node.id(), text);
            combined.add(text);
            // 正文已归入本次运行的历史，后续步骤无需在图状态中继续复制它。
            cleanup.put(outputKey(node), OverAllState.MARK_FOR_REMOVAL);
        }
        if (strategy == Strategy.DEBATE) {
            for (Node node : nodes) {
                remember("argument." + round + "." + node.id(), history.get(node.id()));
            }
        }
        last = combined.toString();
        return cleanup;
    }

    private static String outputKey(Node node) {
        return "reply:" + node.id();
    }

    void remember(String key, String text) {
        history.put(key, text);
    }

    Result result() {
        return new Result("SUCCEEDED", last, Collections.unmodifiableMap(new LinkedHashMap<>(history)));
    }
}
