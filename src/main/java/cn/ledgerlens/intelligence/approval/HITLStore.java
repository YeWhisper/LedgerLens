package cn.ledgerlens.intelligence.approval;

import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.flow.FlowStore;
import cn.ledgerlens.flow.FlowTypes.PausedSignal;
import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.observability.FailureLog;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 审批绑定原运行、原申请人和一次确定的工具调用。恢复任务时使用原来的身份和权限。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class HITLStore {
    private final ApprovalMapper mapper;
    private final RunSignals signals;
    private final FlowStore flows;
    private final TransactionTemplate tx;

    HITLStore(ApprovalMapper mapper, FlowStore flows, TransactionTemplate tx, RunSignals signals) {
        this.signals = signals;
        this.mapper = mapper;
        this.flows = flows;
        this.tx = tx;
    }

    public Gate check(Caller actor, IntelligenceService.Attempt attempt, UUID thread, String tool, String hash,
        Map<String, Object> args) {
        if (attempt == null || thread == null) {
            throw Data.bad("HITL_RUN_REQUIRED");
        }
        UUID run = attempt.run();
        return tx.execute(t -> {
            // 先锁流程再锁网关，同暂停、恢复和事件投递使用一致的顺序。
            var state = mapper.lockFlow(run, actor.tenant(), actor.user(), thread, attempt.epoch(), attempt.number());
            if (!"RUNNING".equals(state)) {
                throw new PausedSignal();
            }
            mapper.request(UUID.randomUUID(), run, actor.tenant(), actor.user(), thread, tool, hash, Data.json(args));
            var row = mapper.lockRequest(run, actor.tenant(), actor.user(), tool, hash);
            var gate = new Gate(row.id(), row.status(), row.receipt() == null ? null : Data.parse(row.receipt()));
            if ("PENDING".equals(gate.status())) {
                flows.control(run, actor.tenant(), actor.user(), false, gate.id());
                event(run, "approval_requested", gate.id(), tool);
            }
            if ("APPROVED".equals(gate.status())) {
                int claimed = mapper.beginExecution(gate.id());
                if (claimed == 1) {
                    return new Gate(gate.id(), "GRANTED", null);
                }
                mapper.expireApproved(gate.id());
                return new Gate(gate.id(), "EXPIRED", null);
            }
            return gate;
        });
    }

    public void completed(UUID id, List<IntelligenceService.Evidence> evidence) {
        // 收据在重复推理时可以直接回放。若进程在外部调用中途死亡，保留 EXECUTING 供人工核对。
        mapper.saveReceipt(Data.json(evidence), id);
    }

    public List<Pending> pending(Caller actor, UUID run) {
        boolean reviewer = actor.scopes().contains("review");
        return mapper.pending(actor.tenant(), run, reviewer, actor.user()).stream()
            .map(row -> new Pending(row.id(), row.runId(), row.tool(), Data.parse(row.arguments()), row.expiresAt()))
            .toList();
    }

    public void decide(Caller actor, UUID run, UUID id, boolean approved, String reason) {
        if (!actor.scopes().contains("review")) {
            throw Data.denied();
        }
        if (reason == null || reason.isBlank() || reason.length() > 300) {
            throw Data.bad("HITL_REASON");
        }
        tx.executeWithoutResult(t -> {
            var owner = mapper.lockOwner(run, actor.tenant(), id, false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "HITL_NOT_FOUND"));
            if (actor.user().equals(owner.user())) {
                throw Data.denied();
            }
            var status = approved ? "APPROVED" : "REJECTED";
            if (!owner.waiting() || mapper.decide(status, reason, actor.user(), id) == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "HITL_NOT_PENDING");
            }
            event(run, "approval_decided", id, status);
            flows.control(run, actor.tenant(), owner.user(), true, id);
        });
    }

    @Scheduled(fixedDelay = 30000)
    void expire() {
        for (var row : mapper.expired()) {
            try {
                tx.executeWithoutResult(t -> expireOne(row));
            } catch (RuntimeException failure) {
                // 单笔事务已经回滚，留给下轮重试，不影响其他租户。
                FailureLog.warn(HITLStore.class, failure, "Approval expiry will retry run {} request {}", row.run(), row.id());
            }
        }
    }

    private void expireOne(Expiry row) {
        var owner = mapper.lockOwner(row.run(), row.tenant(), row.id(), true);
        // 先锁流程再更新待办。终态或已转入另一等待项时只结清旧申请，不再发布恢复事件。
        if (mapper.expirePending(row.id()) == 1 && owner.isPresent() && owner.get().waiting()) {
            event(row.run(), "approval_expired", row.id(), "EXPIRED");
            flows.control(row.run(), row.tenant(), owner.get().user(), true, row.id());
        }
    }

    private void event(UUID run, String name, UUID id, String detail) {
        mapper.lockRun(run);
        mapper.appendEvent(run, Data.json(
            Map.of("type", "CUSTOM", "name", name, "value", Map.of("approvalId", id, "detail", detail), "timestamp",
                System.currentTimeMillis())));
        signals.appended(run);
    }

    /**
     * 复核员看到的待办项，包括工具、拟执行的参数及审批截止时间。
     */
    public record Pending(UUID id, UUID runId, String tool, JsonNode arguments, Instant expiresAt) {
    }

    /**
     * 描述一次工具调用当前的审批状态，以及重试时可直接读取的执行回单。
     */
    public record Gate(UUID id, String status, JsonNode receipt) {
    }

    /**
     * 标识一笔到期申请及其所属流程和租户，供后台逐条处理。
     */
    record Expiry(UUID run, String tenant, UUID id) {
    }
}
