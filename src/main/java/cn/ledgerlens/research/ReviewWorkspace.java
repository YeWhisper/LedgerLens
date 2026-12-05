package cn.ledgerlens.research;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static cn.ledgerlens.research.Domain.*;

@RestController
class ReviewWorkspace {
    private final JdbcTemplate db;
    private final JsonCodec json;
    private final RunStore runs;

    ReviewWorkspace(JdbcTemplate db, JsonCodec json, RunStore runs) {
        this.db = db;
        this.json = json;
        this.runs = runs;
    }

    @GetMapping("/v1/session")
    Identity session(JwtAuthenticationToken token) {
        return Identity.from(token);
    }

    @GetMapping("/v1/runs")
    Page history(JwtAuthenticationToken token, @RequestParam(defaultValue = "false") boolean inbox,
                 @RequestParam(required = false) UUID before, @RequestParam(defaultValue = "25") int limit) {
        if (limit < 1 || limit > 100) throw Problem.bad("INVALID_PAGE_SIZE");
        var user = Identity.from(token);
        boolean reviewer = user.scopes().contains("review");
        if (inbox && !reviewer) throw new Problem(org.springframework.http.HttpStatus.FORBIDDEN, "REVIEW_SCOPE_REQUIRED");
        var rows = db.query("""
            SELECT r.id, s.payload->>'portfolio', s.payload->>'asOf', r.status, r.owner_id, r.created_at
            FROM research_run r JOIN snapshot s ON (s.tenant,s.id)=(r.tenant,r.snapshot_id)
            WHERE r.tenant=? AND (r.owner_id=? OR ?)
              AND (NOT ? OR (r.status='DRAFT' AND r.owner_id<>?))
              AND (?::uuid IS NULL OR (r.created_at,r.id) < (
                SELECT created_at,id FROM research_run WHERE id=? AND tenant=? AND (owner_id=? OR ?)))
            ORDER BY r.created_at DESC,r.id DESC LIMIT ?
            """, (rs, n) -> new Entry(rs.getObject(1, UUID.class), rs.getString(2),
                LocalDate.parse(rs.getString(3)), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant()),
            user.tenant(), user.user(), reviewer, inbox, user.user(), before, before, user.tenant(), user.user(), reviewer, limit + 1);
        return rows.size() > limit ? new Page(rows.subList(0, limit), rows.get(limit - 1).id()) : new Page(rows, null);
    }

    @GetMapping("/v1/runs/{id}/workspace")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(JwtAuthenticationToken token, @PathVariable UUID id) {
        var user = Identity.from(token);
        var actor = new Actor(user.tenant(), user.user(), user.scopes().contains("review"));
        var events = runs.timeline(actor, id); // 同一事务校验归属，并固定报告和审计时间线的读取版本。
        return db.queryForObject("""
            SELECT r.owner_id,r.status,r.question,r.result,r.snapshot_id,s.imported_by,s.payload
            FROM research_run r JOIN snapshot s ON (s.tenant,s.id)=(r.tenant,r.snapshot_id)
            WHERE r.id=? AND r.tenant=? AND (r.owner_id=? OR ?)
            """, (rs, n) -> {
                var snapshot = json.read(rs.getString("payload"), Snapshot.class);
                String result = rs.getString("result");
                var report = result == null ? null : json.read(result, Report.class);
                var risk = report == null ? null : report.concentration();
                // 金额以十进制字符串传到浏览器。显示的权重可能相同，是否超限取报告归档时的结论。
                var rows = risk == null ? snapshot.positions().stream()
                    .map(p -> new Holding(p.instrument(), p.marketValue().toPlainString(), null, null)).toList()
                    : risk.exposures().stream().map(p -> new Holding(p.instrument(), p.marketValue().toPlainString(),
                        p.weightPct().toPlainString(), p.exceedsLimit())).toList();
                String total = report != null && report.overview() != null ? report.overview().totalMarketValue().toPlainString() : null;
                return new Detail(id, rs.getObject("snapshot_id", UUID.class), rs.getString("owner_id"), rs.getString("status"),
                    rs.getString("question"), snapshot.portfolio(), snapshot.asOf(), snapshot.currency(), snapshot.sourceRef(),
                    snapshot.policyRef(), rs.getString("imported_by"), snapshot.limitPct().toPlainString(), total,
                    risk != null, rows, report == null ? null : report.message(), events);
            }, id, actor.tenant(), actor.subject(), actor.reviewer());
    }

    record Entry(UUID id, String portfolio, LocalDate asOf, String status, String owner, Instant createdAt) {}
    record Page(List<Entry> items, UUID next) {}
    record Holding(String instrument, String marketValue, String weightPct, Boolean exceedsLimit) {}
    record Detail(UUID id, UUID snapshotId, String owner, String status, String question, String portfolio,
                  LocalDate asOf, String currency, String sourceRef, String policyRef, String importedBy,
                  String limitPct, String total, boolean checked, List<Holding> holdings, String message,
                  List<RunStore.Event> events) {}
}
