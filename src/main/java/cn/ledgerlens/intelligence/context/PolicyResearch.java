package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.connector.EnterpriseTools.Quote;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.ops.asset.AssetRegistry.PolicyVersion;
import cn.ledgerlens.research.HoldingChanges;
import cn.ledgerlens.research.HoldingChanges.Focus;
import cn.ledgerlens.research.HoldingChanges.Period;
import cn.ledgerlens.research.HoldingChanges.Selection;
import cn.ledgerlens.research.execution.AgentEngine.PortfolioSkills.Attribution;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;

import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 对两期估值分别核定适用制度。只检索已发布、按身份可见且有明确生效区间的本地原文。 */
@Service
public class PolicyResearch {
    private final HoldingChanges changes;
    private final AssetRegistry assets;
    private final KnowledgeSearch search;

    public PolicyResearch(HoldingChanges changes, AssetRegistry assets, KnowledgeSearch search) {
        this.changes = changes;
        this.assets = assets;
        this.search = search;
    }

    @Transactional(rollbackFor = Exception.class, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Investigation investigate(Identity who, Focus focus, String question, Investigation prior) {
        Selection selection = changes.select(who, focus);
        var versions = assets.policies(who.tenant(), who.user(), selection.previous().policyRef(),
            selection.current().policyRef());
        var change = selection.change();
        String context = change.instrument() + " " + change.movement() + " " + change.risk() + " 集中度 限额";
        // 同一制度编号可能跨期换版。按各自估值日选版，避免把新规追溯到基准期。
        var previous = retrieve(versions, who, selection.previous(), question, context,
            prior == null ? null : prior.previous());
        var current = retrieve(versions, who, selection.current(), question, context,
            prior == null ? null : prior.current());
        return new Investigation(focus, selection, previous, current);
    }

    private List<PolicyVersion> applicable(List<PolicyVersion> versions, Identity who, Period period) {
        return versions.stream().filter(v -> {
            var body = v.body();
            String start = body.path("effectiveFrom").asText("");
            String end = body.path("effectiveUntil").asText("");
            return v.version() > 0 && body.path("enabled").asBoolean(true)
                && period.policyRef().equals(body.path("policyRef").asText()) && !start.isBlank()
                && start.compareTo(period.asOf()) <= 0 && (end.isBlank() || end.compareTo(period.asOf()) >= 0)
                && who.scopes().containsAll(Data.strings(body.path("requiredScopes")));
        }).toList();
    }

    /** 领取后重核发布指针及每条原文，离线重放仍使用原始归档。 */
    @Transactional(rollbackFor = Exception.class, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public void verify(Identity who, Investigation evidence) {
        var selection = evidence.selection();
        var bound = changes.select(who, evidence.focus());
        if (!selection.previous().snapshotId().equals(bound.previous().snapshotId())
            || !selection.current().snapshotId().equals(bound.current().snapshotId())
            || !selection.change().equals(bound.change())) {
            throw Problem.conflict("REPORT_CHANGED");
        }
        var versions = assets.policies(who.tenant(), who.user(), selection.previous().policyRef(),
            selection.current().policyRef());
        verifyPeriod(applicable(versions, who, selection.previous()), evidence.previous());
        verifyPeriod(applicable(versions, who, selection.current()), evidence.current());
    }

    private void verifyPeriod(List<PolicyVersion> matches, Policy pinned) {
        // 入队时缺少依据，排队期间新发布的制度也不能补入本轮证据。
        if (pinned.asset() == null && pinned.clauses().isEmpty()) {
            return;
        }
        if (matches.size() != 1 || !matches.get(0).name().equals(pinned.asset())
            || matches.get(0).version() != pinned.version()) {
            throw Problem.conflict("POLICY_EDITION_CHANGED");
        }
        // 条号可以跨版本复用，须在锁定版本内唯一匹配条号、标题和正文。
        for (var clause : pinned.clauses()) {
            int found = 0;
            for (var doc : matches.get(0).body().path("documents")) {
                if (clause.source().equals(doc.path("source").textValue())
                    && clause.title().equals(doc.path("title").textValue())
                    && clause.text().equals(doc.path("text").textValue())) {
                    found++;
                }
            }
            if (found != 1) {
                throw Problem.conflict("POLICY_CLAUSE_CHANGED");
            }
        }
    }

    private Policy retrieve(List<PolicyVersion> versions, Identity who, Period period, String question, String context,
        Policy prior) {
        var matches = applicable(versions, who, period);
        // 同一会话不拼接不同发布版本的结论。版本切换、撤回、权限变化均须重新发起。
        if (matches.size() != 1) {
            String status = matches.isEmpty() ? "无可用版本" : "生效区间重叠";
            if (prior != null && !status.equals(prior.status())) {
                throw Problem.conflict("POLICY_EDITION_CHANGED");
            }
            return new Policy(status, null, 0, null, null, List.of(), List.of());
        }
        var version = matches.get(0);
        if (prior != null && (!version.name().equals(prior.asset()) || version.version() != prior.version())) {
            throw Problem.conflict("POLICY_EDITION_CHANGED");
        }
        var body = version.body();
        List<String> previous = prior == null ? List.of() : prior.clauses().stream().map(Clause::source).toList();
        var clauses = search.policy(body.path("documents"), question, context, previous)
            .stream().map(h -> new Clause(h.source(), h.title(), h.text())).toList();
        return new Policy(clauses.isEmpty() ? "未命中条款" : "已命中", version.name(), version.version(),
            body.path("effectiveFrom").asText(), body.path("effectiveUntil").asText(null), clauses,
            Data.strings(body.path("requiredScopes")));
    }

    /** 本轮检索到的原文，出处来自发布记录。 */
    public record Clause(String source, String title, String text) {
    }

    /** 一期的检索结果，缺失和多版本冲突都不能作为制度依据。 */
    public record Policy(String status, String asset, int version, String effectiveFrom, String effectiveUntil,
                         List<Clause> clauses, List<String> requiredScopes) {
    }

    /** 随任务持久化的独立证据，失败重试与回放不重新检索。 */
    public record Investigation(Focus focus, Selection selection, Policy previous, Policy current, Analysis analysis) {
        public Investigation(Focus focus, Selection selection, Policy previous, Policy current) {
            this(focus, selection, previous, current, null);
        }

        public Investigation analyzed(Analysis value) {
            return new Investigation(focus, selection, previous, current, value);
        }
    }

    /** 网关领取后一次性补充的业务证据。行情与限额判定独立。 */
    public record Analysis(Attribution attribution, String policyChange, Quote quote) {
        public Analysis withoutQuote() {
            return new Analysis(attribution, policyChange, Quote.missing("未授权行情"));
        }
    }
}
