package cn.ledgerlens.research.execution;

import cn.ledgerlens.research.Domain.*;
import cn.ledgerlens.research.HoldingChanges;
import cn.ledgerlens.research.execution.strategy.WorkflowStrategy;
import cn.ledgerlens.research.execution.strategy.WorkflowStrategyRegistry;
import cn.ledgerlens.runtime.FinancialHarness;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 对已绑定的估值快照执行检查。模型选择工具，Java 工具计算金额，Worker 负责归档。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class AgentEngine {
    private static final Duration REVIEW_TIMEOUT = Duration.ofSeconds(45);
    private final WorkflowStrategyRegistry strategies;

    AgentEngine(WorkflowStrategyRegistry strategies) {
        this.strategies = strategies;
    }

    /**
     * 执行投研任务，避免将缺少市值或集中度的复核报告送审。
     *
     * @param job 已领取且绑定估值快照的任务
     * @return 供队列写回的报告和执行证据
     * @throws IllegalStateException 显式复核任务缺少必要的检查结果时抛出
     */
    public Output execute(WorkQueue.Job job) {
        var output = runWithHarness(job, strategies.resolve(job.workflow()));
        // 普通提问允许单项查询和澄清。指定复核工作流时，由队列重试缺项的报告。
        if (job.workflow() != null && (output.report().overview() == null || output.report().concentration() == null)) {
            throw new IllegalStateException("INCOMPLETE_HOLDINGS_REVIEW");
        }
        return output;
    }

    /**
     * 为本次尝试独立绑定快照工具和运行环境。
     *
     * @param job 当前任务及其执行身份
     * @param strategy 本次任务的模型和工具调度策略
     * @return 工具生成的报告及审计信息
     */
    private Output runWithHarness(WorkQueue.Job job, WorkflowStrategy strategy) {
        // 加载用户的快照
        var skills = new PortfolioSkills(job.snapshot());
        // 创建工具包并注册技能
        var toolkit = strategy.createToolkit();
        toolkit.registerTool(skills);

        var runtime = new FinancialHarness(job.tenant(), "LedgerLens", toolkit);
        // 配置运行时环境
        var builder = runtime.builder().maxIters(2).maxRetries(1)
            .sysPrompt("""
                你负责金融内部报表意图分派。查询总值、规模或持仓数量用 portfolio_overview。
                查询集中度、持仓权重、越限明细用 concentration_check。可同时调用两者。
                交易指令、预测、含糊或无关问题调用 clarify。始终调用工具。不要生成数值。
                """);
        strategy.configure(builder);
        // 构建运行时环境
        try (runtime; HarnessAgent agent = runtime.build()) {
            var ctx = RuntimeContext.builder().sessionId(job.id().toString()).userId(job.owner()).build();
            agent.call(job.question(), ctx).block(REVIEW_TIMEOUT);
        }
        return skills.output(job.snapshotId(), strategy.providerModel(), runtime.recordedEntries(job.id().toString()));
    }

    /**
     * 将智能体的执行状态、报告、工具证据和模型信息交给后台任务归档。
     */
    public record Output(String state, Report report, List<String> tools, String model, long transcriptEntries) {
    }

    /**
     * 为一次持仓检查提供估值汇总、集中度计算和问题澄清工具。
     */
    public static final class PortfolioSkills {
        private final Object resultLock = new Object();
        private final Snapshot snapshot;
        private final Set<String> used = new LinkedHashSet<>();
        private Overview overview;
        private Risk risk;

        PortfolioSkills(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        /** 分别固定限额和权重做反事实检查，偏差使用市值原数，正值表示超限。 */
        public static Attribution attribute(HoldingChanges.Selection selection) {
            var previous = selection.previous();
            var current = selection.current();
            var change = selection.change();
            BigDecimal before = new BigDecimal(change.previousValue());
            BigDecimal after = new BigDecimal(change.currentValue());
            BigDecimal limitDelta = current.limitPct().subtract(previous.limitPct());
            // 只改限额时保留基准期分母，只改权重时沿用原限额，避免把两项变化都归给持仓。
            boolean limitOnly = HoldingChanges.over(before, previous.total(), current.limitPct());
            boolean weightOnly = change.exceedsPreviousLimit();
            String reason;
            if ("新增超限".equals(change.risk())) {
                if (weightOnly && limitOnly) {
                    reason = "权重上升或限额收紧，任一变化都足以触发超限。";
                } else if (weightOnly) {
                    reason = "即使沿用原限额，本期权重也已超限。";
                } else if (limitOnly) {
                    reason = "限额收紧已足以触发超限，基准权重按新限额也会超限。";
                } else {
                    // 例如权重从 8% 升至 11%，上限从 12% 降至 10%，两项同时变化才超限 1 个百分点。
                    reason = "权重上升与限额收紧共同触发超限，单项变化均不足以触发。";
                }
            } else {
                reason = "本期权重按原限额" + (weightOnly ? "超限" : "未超限")
                    + "，基准权重按本期限额" + (limitOnly ? "超限" : "未超限") + "。";
            }
            return new Attribution("concentration-v1", HoldingChanges.gap(before, previous),
                HoldingChanges.gap(after, current), limitDelta.toPlainString(), limitOnly, reason);
        }

        /** 按两期估值归档的限额偏差、限额变化与反事实结论，单位均为百分点。 */
        public record Attribution(String version, String previousGap, String currentGap, String limitDelta,
                                  boolean previousExceedsCurrentLimit, String reason) {
        }

        // returnDirect 在工具成功后结束本轮。金额只出现在服务端的结构化结果里。
        @Tool(name = "portfolio_overview", description = "读取已绑定快照的总市值和头寸数量", returnDirect = true)
        public String overview() {
            synchronized (resultLock) {
                overview = snapshot.overview();
                used.add("portfolio_overview");
                return "组合概览已生成";
            }
        }

        @Tool(name = "concentration_check", description = "逐项检查已绑定快照的持仓权重和集中度上限",
            returnDirect = true)
        public String risk() {
            synchronized (resultLock) {
                risk = snapshot.concentration();
                used.add("concentration_check");
                return "集中度明细已生成";
            }
        }

        @Tool(name = "clarify", description = "需要澄清，或请求超出只读报表范围", returnDirect = true)
        public String clarify() {
            synchronized (resultLock) {
                used.add("clarify");
                return "请指定组合概览或集中度检查";
            }
        }

        Output output(UUID id, String modelName, long transcriptEntries) {
            synchronized (resultLock) {
                // used以使用的tools
                if (used.isEmpty()) {
                    throw new IllegalStateException("MODEL_DID_NOT_CALL_TOOL");
                }
                boolean clarify = used.contains("clarify");
                var report =
                    new Report(id, snapshot.portfolio(), snapshot.asOf(), snapshot.currency(), snapshot.sourceRef(),
                        clarify ? null : overview, clarify ? null : risk,
                        clarify ? "请说明要查询组合概览还是检查持仓集中度。" : null);
                return new Output(clarify ? "NEEDS_INPUT" : "DRAFT", report, List.copyOf(used), modelName, transcriptEntries);
            }
        }
    }
}
