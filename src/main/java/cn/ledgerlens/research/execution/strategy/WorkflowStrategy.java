package cn.ledgerlens.research.execution.strategy;

import cn.ledgerlens.research.Domain.Workflow;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;

/**
 * 为每次投研执行选择工具调度方式、模型和中间件。共享策略不保存用户快照或运行结果。
 */
public interface WorkflowStrategy {
    /**
     * 声明策略负责的投研工作流。
     *
     * @return 注册策略时使用的工作流类型
     */
    Workflow workflow();

    /**
     * 创建本次执行专用的工具包，避免并发任务共用已绑定快照的工具。
     *
     * @return 尚未注册业务工具的工具包
     */
    Toolkit createToolkit();

    /**
     * 装配本工作流的模型和调用中间件。
     *
     * @param builder 已设置通用执行参数的智能体构建器
     */
    void configure(HarnessAgent.Builder builder);

    /**
     * 提供审计事件所需的模型名称。
     *
     * @return 配置的模型名称，本地固定分派时返回 {@code null} 并按工作流记录
     */
    String providerModel();
}
