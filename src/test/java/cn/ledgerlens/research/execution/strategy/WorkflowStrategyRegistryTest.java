package cn.ledgerlens.research.execution.strategy;

import cn.ledgerlens.research.Domain.Workflow;
import cn.ledgerlens.runtime.ModelCallLimiter;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.*;

/** 验证策略选择、独立工具包和共享限流中间件的装配。 */
class WorkflowStrategyRegistryTest {
    private final Model model = mock(Model.class);
    private final ModelCallLimiter limiter = new ModelCallLimiter(1);
    private final HoldingsReviewStrategy holdings = new HoldingsReviewStrategy(model, limiter);
    private final ReviewPacketStrategy packet = new ReviewPacketStrategy();

    @Test
    void rejectsAmbiguousOrIncompleteRegistration() {
        assertThatIllegalStateException()
            .isThrownBy(() -> new WorkflowStrategyRegistry(List.of(holdings, packet, packet)))
            .withMessageContaining("Duplicate research strategy: REVIEW_PACKET");
        assertThatIllegalStateException()
            .isThrownBy(() -> new WorkflowStrategyRegistry(List.of(packet)))
            .withMessageContaining("Missing research strategy: HOLDINGS_REVIEW");
    }

    @Test
    void ordinaryQuestionsShareTheProviderAndLimiterWithHoldingsChecks() {
        var registry = new WorkflowStrategyRegistry(List.of(packet, holdings));
        assertThat(registry.resolve(null)).isSameAs(holdings);
        assertThat(registry.resolve(Workflow.HOLDINGS_REVIEW)).isSameAs(holdings);
        var builder = mock(HarnessAgent.Builder.class, RETURNS_SELF);
        holdings.configure(builder);
        verify(builder).model(model);
        verify(builder).middleware(limiter);
        assertThat(holdings.createToolkit()).isNotSameAs(holdings.createToolkit());
    }

    @Test
    void packetDoesNotInstallTheProviderLimiter() {
        var registry = new WorkflowStrategyRegistry(List.of(holdings, packet));
        var strategy = registry.resolve(Workflow.REVIEW_PACKET);
        var builder = mock(HarnessAgent.Builder.class, RETURNS_SELF);
        strategy.configure(builder);
        verify(builder).model(isA(ReviewPacketModel.class));
        verifyNoMoreInteractions(builder);
        assertThat(strategy.createToolkit()).isNotSameAs(strategy.createToolkit());
    }
}
