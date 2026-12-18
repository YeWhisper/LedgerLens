package cn.ledgerlens.research.execution.strategy;

import cn.ledgerlens.research.Domain.Workflow;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 按工作流注册 Spring 提供的执行策略，启动时检查重复和遗漏的类型。 */
@Component
public final class WorkflowStrategyRegistry {
    private final Map<Workflow, WorkflowStrategy> strategies;

    public WorkflowStrategyRegistry(List<WorkflowStrategy> candidates) {
        var registered = new EnumMap<Workflow, WorkflowStrategy>(Workflow.class);
        for (WorkflowStrategy strategy : candidates) {
            Workflow workflow = strategy.workflow();
            if (registered.putIfAbsent(workflow, strategy) != null) {
                throw new IllegalStateException("Duplicate research strategy: " + workflow);
            }
        }
        for (Workflow workflow : Workflow.values()) {
            if (!registered.containsKey(workflow)) {
                throw new IllegalStateException("Missing research strategy: " + workflow);
            }
        }
        this.strategies = Map.copyOf(registered);
    }

    /**
     * 普通提问沿用持仓检查的模型分派方式，原任务仍保留空工作流以允许单项查询。
     *
     * @param workflow 申请指定的工作流，普通提问为 {@code null}
     * @return 对应的无状态执行策略
     */
    public WorkflowStrategy resolve(Workflow workflow) {
        return strategies.get(workflow == null ? Workflow.HOLDINGS_REVIEW : workflow);
    }
}
