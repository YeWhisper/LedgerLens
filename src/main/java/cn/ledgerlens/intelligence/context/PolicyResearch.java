package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.ops.asset.AssetRegistry.PolicyVersion;
import cn.ledgerlens.research.HoldingChanges;
import cn.ledgerlens.research.HoldingChanges.Focus;
import cn.ledgerlens.research.HoldingChanges.Period;
import cn.ledgerlens.research.HoldingChanges.Selection;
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
        var previous = retrieve(versions, who, selection.previous(), question, context,
            prior == null ? null : prior.previous());
        var current = retrieve(versions, who, selection.current(), question, context,
            prior == null ? null : prior.current());
        return new Investigation(focus, selection, previous, current);
    }

    private Policy retrieve(List<PolicyVersion> versions, Identity who, Period period, String question, String context,
        Policy prior) {
        var matches = versions.stream().filter(v -> {
            var body = v.body();
            String start = body.path("effectiveFrom").asText("");
            String end = body.path("effectiveUntil").asText("");
            return period.policyRef().equals(body.path("policyRef").asText()) && !start.isBlank()
                && start.compareTo(period.asOf()) <= 0 && (end.isBlank() || end.compareTo(period.asOf()) >= 0)
                && who.scopes().containsAll(Data.strings(body.path("requiredScopes")));
        }).toList();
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
    public record Investigation(Focus focus, Selection selection, Policy previous, Policy current) {
    }
}
