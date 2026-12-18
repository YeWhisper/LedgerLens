package cn.ledgerlens.flow;

import cn.ledgerlens.flow.FlowTypes.Node;
import cn.ledgerlens.flow.FlowTypes.Reply;
import java.util.List;
import java.util.Map;

/**
 * 编排器决定执行顺序，执行入口决定如何调用节点。正式任务在步骤边界写入检查点，
 * 运营试跑只需提供模拟回复，不创建数据库记录。
 */
@FunctionalInterface
public interface WorkflowExecution {
    /** 同一步骤内的节点共享一个待办序号，必须在分发任务前一次性创建检查点。 */
    default void start(String step, List<Node> nodes) {
    }

    /**
     * 执行单个节点，恢复任务时允许直接返回已保存的结果。
     *
     * @param step 持久化步骤名，切换编排器时保持一致
     * @param round 当前轮次或依赖层号
     * @param node 本次调用的智能体节点
     * @param upstream 允许该节点读取的上游输出
     * @param choices 决策节点允许委派的目标，普通节点为空列表
     * @return 节点正文及路由决定
     */
    Reply invoke(String step, int round, Node node, Map<String, String> upstream, List<String> choices);

    /** 当前步骤所有节点均成功后，标记本步完成。 */
    default void finish(String step) {
    }
}
