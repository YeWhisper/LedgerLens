package cn.ledgerlens.research.execution;

import cn.ledgerlens.bootstrap.ModelConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;

import static cn.ledgerlens.research.Domain.*;
import static org.assertj.core.api.Assertions.*;

/**
 * 核对持仓集中度的边界值，以及智能体生成报告前所需的工具证据。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public class AgentTest {
    public static final UUID ID = UUID.fromString("030bccb3-ce36-4025-a337-55159d712fa3");
    static WorkQueue.Job question(String text) {
        return new WorkQueue.Job(UUID.randomUUID(), "bank-a", "analyst", ID, text, null, snapshot(), 1);
    }
    public static Snapshot snapshot() {
        return new Snapshot("教学组合", LocalDate.of(2025,1,2), "CNY", "NAV-001", "LIMIT-V1",
                new BigDecimal("30"), List.of(new Position("AAA", new BigDecimal("300.04")),
                new Position("BBB", new BigDecimal("300.00")), new Position("CCC", new BigDecimal("399.96"))));
    }

    @Test void limitUsesUnroundedWeightAndStrictGreaterThan() {
        var positions = concentration(snapshot()).exposures();
        assertThat(positions).extracting(Exposure::instrument).containsExactly("CCC","AAA","BBB");
        assertThat(positions.get(1).weightPct()).isEqualByComparingTo("30.00");
        assertThat(positions.get(1).exceedsLimit()).isTrue();
        assertThat(positions.get(2).exceedsLimit()).isFalse();
    }

    @Test void sameInstrumentCannotBeSplitToHideExposure() {
        var s = snapshot();
        var split = new Snapshot(s.portfolio(),s.asOf(),s.currency(),s.sourceRef(),s.policyRef(),s.limitPct(),
                List.of(s.positions().get(0),s.positions().get(0)));
        assertThatThrownBy(split::validateBusinessRules).hasMessage("DUPLICATE_INSTRUMENT");
    }

    @Test void incompleteProductCheckCannotBecomeADraft() {
        var job = new WorkQueue.Job(UUID.randomUUID(), "bank-a", "analyst", ID, "只查市值",
                Workflow.HOLDINGS_REVIEW, snapshot(), 1);
        assertThatThrownBy(() -> new AgentEngine(new ModelConfig().localModel()).execute(job))
                .hasMessage("INCOMPLETE_HOLDINGS_REVIEW");
    }

    @Test void realAgentCanCallTwoToolsInOneTurn() {
        var out = new AgentEngine(new ModelConfig().localModel()).execute(question("看概览和集中度"));
        assertThat(out.transcriptEntries()).isPositive();
        assertThat(out.tools()).containsExactlyInAnyOrder("portfolio_overview","concentration_check");
        assertThat(out.report().overview().totalMarketValue()).isEqualByComparingTo("1000.00");
        assertThat(out.report().concentration().exposures()).hasSize(3);
    }

    @Test void unsupportedRequestHasNoFinancialReport() {
        var out = new AgentEngine(new ModelConfig().localModel()).execute(question("为我买入"));
        assertThat(out.state()).isEqualTo("NEEDS_INPUT");
        assertThat(out.report().concentration()).isNull();
        assertThat(out.report().overview()).isNull();
    }
}
