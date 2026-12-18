package cn.ledgerlens.research.review;

import cn.ledgerlens.dispatch.SubmissionLimit;
import cn.ledgerlens.research.Domain.Actor;
import cn.ledgerlens.research.Domain.Question;
import cn.ledgerlens.research.Domain.Review;
import cn.ledgerlens.research.Domain.Snapshot;
import cn.ledgerlens.research.PortfolioSnapshots;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 接收估值快照和检查申请，提供报告、依据、时间线及人工复核接口。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v1")
class ResearchController {
    private final RunStore store;
    /**
     * 提交限制
     */
    private final SubmissionLimit limit;
    private final PortfolioSnapshots snapshots;

    ResearchController(RunStore store, PortfolioSnapshots snapshots, SubmissionLimit limit) {
        this.limit = limit;
        this.store = store;
        this.snapshots = snapshots;
    }

    private Actor actor(JwtAuthenticationToken token) {
        return new Actor(token.getToken().getClaimAsString("tenant_id"), token.getName(),
            token.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("SCOPE_review")));
    }
    /**
     * 导入估值快照。
     */
    @PutMapping("/snapshots/{id}")
    ResponseEntity<?> snapshot(JwtAuthenticationToken jwt, @PathVariable UUID id,
        @Valid @RequestBody Snapshot snapshot) {
        boolean created = snapshots.importSnapshot(actor(jwt), id, snapshot);
        return ResponseEntity.status(created ? 201 : 200).body(Map.of("snapshotId", id));
    }
    /**
     * 提交检查申请。
     */
    @PostMapping("/runs")
    ResponseEntity<?> submit(JwtAuthenticationToken jwt, @RequestHeader("Idempotency-Key") String key,
        @Valid @RequestBody Question question) {
        var requester = actor(jwt);
        limit.check(requester.tenant());
        RunStore.Ticket ticket = store.submit(requester, key, question);
        return ResponseEntity.status(ticket.replay() ? 200 : 202).location(URI.create("/v1/runs/" + ticket.id()))
            .body(ticket);
    }
    /**
     * 获取检查申请报告。
     */
    @GetMapping("/runs/{id}")
    RunStore.View view(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        return store.view(actor(jwt), id);
    }

    /**
     * 获取检查申请时间线。
     */
    @GetMapping("/runs/{id}/events")
    List<RunStore.Event> events(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        return store.timeline(actor(jwt), id);
    }
    /**
     * 获取检查申请依据。
     */
    @GetMapping("/runs/{id}/evidence")
    RunStore.Evidence evidence(JwtAuthenticationToken jwt, @PathVariable UUID id) {
        return store.evidence(actor(jwt), id);
    }
    /**
     * 获取待处理检查申请列表。
     */
    @GetMapping("/reviews")
    List<RunStore.Pending> pending(JwtAuthenticationToken jwt, @RequestParam(required = false) UUID after,
        @RequestParam(defaultValue = "25") int limit) {
        return store.pending(actor(jwt), after, limit);
    }
    /**
     * 处理检查申请。
     */
    @PostMapping("/runs/{id}/review")
    RunStore.View review(JwtAuthenticationToken jwt, @PathVariable UUID id, @Valid @RequestBody Review review) {
        return store.review(actor(jwt), id, review);
    }
}
