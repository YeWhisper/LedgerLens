package cn.ledgerlens.intelligence;

import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/v1/runs/{runId}/hitl")
class HITLApi {
    private final HITLStore store;

    HITLApi(HITLStore store) {
        this.store = store;
    }

    private static Caller caller(JwtAuthenticationToken auth) {
        var who = Identity.from(auth);
        return new Caller(who.tenant(), who.user(), who.scopes(), "gateway");
    }

    @GetMapping
    List<HITLStore.Pending> pending(JwtAuthenticationToken auth, @PathVariable UUID runId) {
        return store.pending(caller(auth), runId);
    }

    @PostMapping("/{approvalId}/decision")
    Map<String, Object> decide(JwtAuthenticationToken auth, @PathVariable UUID runId, @PathVariable UUID approvalId,
        @RequestBody Decision decision) {
        boolean allow = decision.resolve();
        store.decide(caller(auth), runId, approvalId, allow, decision.reason());
        return Map.of("runId", runId, "status", allow ? "APPROVED" : "REJECTED");
    }

    record Decision(Boolean approved, String reason, String instruction) {
        boolean resolve() {
            if (instruction == null && approved != null)
                return approved;
            Boolean intent = switch (Objects.toString(instruction, "").strip()) {
                case "同意", "同意执行", "批准", "确认执行" -> true;
                case "拒绝", "拒绝执行", "不同意", "不批准" -> false;
                default -> null;
            };
            if (intent == null || approved != null && !approved.equals(intent))
                throw Problem.bad("HITL_DECISION_REQUIRED");
            return intent;
        }
    }
}
