package cn.ledgerlens.research.execution;

import cn.ledgerlens.runtime.FinancialHarness;
import cn.ledgerlens.runtime.ModelCallLimiter;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import static cn.ledgerlens.research.Domain.*;
/**
 * 对已绑定的估值快照执行检查。模型选择工具，Java 工具计算金额，Worker 负责归档。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class AgentEngine {
    private final Model model;
    private final ModelCallLimiter modelCalls;

    AgentEngine(Model model) {
        this(model, new ModelCallLimiter(ModelCallLimiter.DEFAULT_LIMIT));
    }

    @Autowired
    AgentEngine(Model model, ModelCallLimiter modelCalls) {
        this.model = model;
        this.modelCalls = modelCalls;
    }

    public Output execute(WorkQueue.Job job) {
        if (job.workflow() == Workflow.REVIEW_PACKET) {
            // 标准复核包有固定步骤。与自然语言模式复用同一组工具，也沿用同一条审批链。
            var skills = new PortfolioSkills(job.snapshot());
            skills.overview();
            skills.risk();
            return skills.output(job.snapshotId(), null, 0);
        }
        var output = runWithHarness(job);
        // 工作台承诺同时检查市值和集中度。模型少调一个工具时由队列重试，避免将半份报告送审。
        if (job.workflow() == Workflow.HOLDINGS_REVIEW
            && (output.report().overview() == null || output.report().concentration() == null))
            throw new IllegalStateException("INCOMPLETE_HOLDINGS_REVIEW");
        return output;
    }

    private Output runWithHarness(WorkQueue.Job job) {
        // 每次尝试独享工具实例。租户、快照和限额在提交阶段已绑定，模型没有改写它们的参数。
        var skills = new PortfolioSkills(job.snapshot());
        var toolkit = new Toolkit();
        toolkit.registerTool(skills);
        var runtime = new FinancialHarness(job.tenant(), "LedgerLens", toolkit);
        runtime.builder().model(model).middleware(modelCalls).maxIters(2).maxRetries(1)
            .sysPrompt("""
                你负责金融内部报表意图分派。查询总值、规模或持仓数量用 portfolio_overview。
                查询集中度、持仓权重、越限明细用 concentration_check。可同时调用两者。
                交易指令、预测、含糊或无关问题调用 clarify。始终调用工具。不要生成数值。
                """);
        try (runtime; var agent = runtime.build()) {
            var ctx = RuntimeContext.builder().sessionId(job.id().toString()).userId(job.owner()).build();
            agent.call(job.question(), ctx).block(Duration.ofSeconds(45));
        }
        return skills.output(job.snapshotId(), model.getModelName(), runtime.recordedEntries(job.id().toString()));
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
        private final Snapshot snapshot;
        private final Set<String> used = new LinkedHashSet<>();
        private Overview overview;
        private Risk risk;

        PortfolioSkills(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        // returnDirect 在工具成功后结束本轮。金额只出现在服务端的结构化结果里。
        @Tool(name = "portfolio_overview", description = "读取已绑定快照的总市值和头寸数量", returnDirect = true)
        public synchronized String overview() {
            overview = snapshot.overview();
            used.add("portfolio_overview");
            return "组合概览已生成";
        }

        @Tool(name = "concentration_check", description = "逐项检查已绑定快照的持仓权重和集中度上限",
            returnDirect = true)
        public synchronized String risk() {
            risk = snapshot.concentration();
            used.add("concentration_check");
            return "集中度明细已生成";
        }

        @Tool(name = "clarify", description = "需要澄清，或请求超出只读报表范围", returnDirect = true)
        public synchronized String clarify() {
            used.add("clarify");
            return "请指定组合概览或集中度检查";
        }

        synchronized Output output(UUID id, String modelName, long transcriptEntries) {
            if (used.isEmpty())
                throw new IllegalStateException("MODEL_DID_NOT_CALL_TOOL");
            boolean clarify = used.contains("clarify");
            var report =
                new Report(id, snapshot.portfolio(), snapshot.asOf(), snapshot.currency(), snapshot.sourceRef(),
                    clarify ? null : overview, clarify ? null : risk,
                    clarify ? "请说明要查询组合概览还是检查持仓集中度。" : null);
            return new Output(clarify ? "NEEDS_INPUT" : "DRAFT", report, List.copyOf(used), modelName, transcriptEntries);
        }
    }
}
