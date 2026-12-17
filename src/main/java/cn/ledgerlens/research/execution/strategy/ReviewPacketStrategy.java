package cn.ledgerlens.research.execution.strategy;

import cn.ledgerlens.research.Domain.Workflow;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Component;

/** 标准复核包由本地模型固定分派两项检查，不占用外部模型的并发额度。 */
@Component
public final class ReviewPacketStrategy implements WorkflowStrategy {
    private final ReviewPacketModel model = new ReviewPacketModel();

    @Override
    public Workflow workflow() {
        return Workflow.REVIEW_PACKET;
    }

    @Override
    public Toolkit createToolkit() {
        // 先汇总市值再检查集中度，工具执行顺序与审计时间线一致。
        return new Toolkit(ToolkitConfig.builder().parallel(false).build());
    }

    @Override
    public void configure(HarnessAgent.Builder builder) {
        builder.model(model);
    }

    @Override
    public String providerModel() {
        return null;
    }
}
