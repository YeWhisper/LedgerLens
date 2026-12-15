package cn.ledgerlens.research.review;

import cn.ledgerlens.research.HoldingChanges;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static cn.ledgerlens.research.Domain.*;

/**
 * 为工作台页面读取当前身份、报告列表与详情，将持仓和复核记录组合成页面数据。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
class ReviewWorkspace {
    private final WorkspaceMapper mapper;
    private final JsonCodec json;
    private final RunStore runs;
    private final HoldingChanges changes;

    ReviewWorkspace(WorkspaceMapper mapper, JsonCodec json, RunStore runs, HoldingChanges changes) {
        this.mapper = mapper;
        this.json = json;
        this.runs = runs;
        this.changes = changes;
    }

    @GetMapping("/v1/runs/{id}/changes")
    HoldingChanges.Comparison changes(JwtAuthenticationToken token, @PathVariable UUID id,
        @RequestParam(required = false) UUID baselineId) {
        return changes.compare(Identity.from(token), id, baselineId);
    }

    @GetMapping("/v1/session")
    Identity session(JwtAuthenticationToken token) {
        return Identity.from(token);
    }

    @GetMapping("/v1/runs")
    Page history(JwtAuthenticationToken token, @RequestParam(defaultValue = "false") boolean inbox,
                 @RequestParam(required = false) UUID before, @RequestParam(defaultValue = "25") int limit) {
        if (limit < 1 || limit > 100) {
            throw Problem.bad("INVALID_PAGE_SIZE");
        }
        var user = Identity.from(token);
        boolean reviewer = user.scopes().contains("review");
        if (inbox && !reviewer) {
            throw new Problem(org.springframework.http.HttpStatus.FORBIDDEN, "REVIEW_SCOPE_REQUIRED");
        }
        var rows = mapper.history(user.tenant(), user.user(), reviewer, inbox, before, limit + 1);
        return rows.size() > limit ? new Page(rows.subList(0, limit), rows.get(limit - 1).id()) : new Page(rows, null);
    }

    @GetMapping("/v1/runs/{id}/workspace")
    @Transactional(rollbackFor = Exception.class, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(JwtAuthenticationToken token, @PathVariable UUID id) {
        var user = Identity.from(token);
        var actor = new Actor(user.tenant(), user.user(), user.scopes().contains("review"));
        var events = runs.timeline(actor, id); // 同一事务校验归属，并固定报告和审计时间线的读取版本。
        var row = mapper.detail(id, actor.tenant(), actor.subject(), actor.reviewer());
        var snapshot = json.read(row.payload(), Snapshot.class);
        String result = row.result();
        var report = result == null ? null : json.read(result, Report.class);
        var risk = report == null ? null : report.concentration();
        String total = report != null && report.overview() != null ? report.overview().totalMarketValue().toPlainString() : null;
        return new Detail(id, row.snapshotId(), row.ownerId(), row.status(),
            row.question(), snapshot.portfolio(), snapshot.asOf(), snapshot.currency(), snapshot.sourceRef(),
            snapshot.policyRef(), row.importedBy(), snapshot.limitPct().toPlainString(), total,
            risk != null, holdings(snapshot, risk), report == null ? null : report.message(), events);
    }

    /** 检查前展示原始持仓，检查后读取归档结论。传给浏览器的金额保留精确小数。 */
    private List<Holding> holdings(Snapshot snapshot, Risk risk) {
        if (risk == null) {
            return snapshot.positions().stream()
                .map(p -> new Holding(p.instrument(), p.marketValue().toPlainString(), null, null))
                .toList();
        }
        return risk.exposures().stream()
            .map(p -> new Holding(p.instrument(), p.marketValue().toPlainString(),
                p.weightPct().toPlainString(), p.exceedsLimit()))
            .toList();
    }

    /**
     * 工作台列表中的一条报告摘要，供按组合、日期和状态定位报告。
     */
    record Entry(UUID id, String portfolio, LocalDate asOf, String status, String owner, Instant createdAt) {}
    /**
     * 一页报告摘要和下一页的游标。
     */
    record Page(List<Entry> items, UUID next) {}
    /**
     * 页面展示的一笔持仓，保留精确的市值文本以及已计算的风险标记。
     */
    record Holding(String instrument, String marketValue, String weightPct, Boolean exceedsLimit) {}
    /**
     * 汇集单份报告的持仓、制度依据和执行历史，供复核员逐项核对。
     */
    record Detail(UUID id, UUID snapshotId, String owner, String status, String question, String portfolio,
                  LocalDate asOf, String currency, String sourceRef, String policyRef, String importedBy,
                  String limitPct, String total, boolean checked, List<Holding> holdings, String message,
                  List<RunStore.Event> events) {}
}
