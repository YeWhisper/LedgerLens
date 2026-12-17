package cn.ledgerlens.research.execution.strategy;

import cn.ledgerlens.research.Domain.Workflow;
import cn.ledgerlens.runtime.ModelCallLimiter;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Component;

/**
 * 持仓检查和普通提问共用配置的模型，由模型选择检查工具，并使用应用级并发额度。
 */
@Component
public final class HoldingsReviewStrategy implements WorkflowStrategy {
    private final Model model;
    private final ModelCallLimiter modelCalls;

    public HoldingsReviewStrategy(Model model, ModelCallLimiter modelCalls) {
        this.model = model;
        this.modelCalls = modelCalls;
    }

    @Override
    public Workflow workflow() {
        return Workflow.HOLDINGS_REVIEW;
    }

    @Override
    public Toolkit createToolkit() {
        return new Toolkit();
    }

    @Override
    public void configure(HarnessAgent.Builder builder) {
        builder.model(model).middleware(modelCalls);
    }

    @Override
    public String providerModel() {
        return model.getModelName();
    }
}
