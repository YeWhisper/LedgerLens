package cn.ledgerlens.intelligence.approval;

import cn.ledgerlens.flow.FlowEngine;
import cn.ledgerlens.flow.FlowTypes.PausedSignal;
import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import cn.ledgerlens.intelligence.IntelligenceService;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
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
    private final JdbcTemplate db;
    private final FlowEngine flows;
    private final TransactionTemplate tx;

    HITLStore(JdbcTemplate db, FlowEngine flows, TransactionTemplate tx) {
        this.db = db;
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
            var state = db.query("""
                    SELECT f.status FROM flow_instance f JOIN gw_run g ON g.id=f.id
                    WHERE f.id=? AND f.tenant=? AND f.owner_id=? AND g.thread_id=?
                    AND g.resume_epoch=? AND g.attempt=? AND g.state='RUNNING' AND g.lease_until>now() AND f.lease_until>now()
                    FOR UPDATE OF f
                    """, (rs, n) -> rs.getString(1), run, actor.tenant(), actor.user(), thread, attempt.epoch(),
                attempt.number());
            if (!state.equals(List.of("RUNNING"))) {
                throw new PausedSignal();
            }
            db.update("""
                INSERT INTO hitl_request(id,run_id,tenant,subject,thread_id,tool_name,args_hash,arguments)
                VALUES(?,?,?,?,?,?,?,?::jsonb) ON CONFLICT (run_id,tool_name,args_hash) DO NOTHING
                """, UUID.randomUUID(), run, actor.tenant(), actor.user(), thread, tool, hash, Data.json(args));
            var gate = db.queryForObject("""
                    SELECT id,status,receipt FROM hitl_request WHERE run_id=? AND tenant=? AND subject=?
                    AND tool_name=? AND args_hash=? FOR UPDATE
                    """, (rs, n) -> new Gate(rs.getObject(1, UUID.class), rs.getString(2),
                    rs.getString(3) == null ? null : Data.parse(rs.getString(3))), run, actor.tenant(), actor.user(), tool,
                hash);
            if ("PENDING".equals(gate.status())) {
                flows.pause(run, actor.tenant(), actor.user());
                event(run, "approval_requested", gate.id(), tool);
            }
            if ("APPROVED".equals(gate.status())) {
                int claimed = db.update("""
                    UPDATE hitl_request SET status='EXECUTING' WHERE id=? AND status='APPROVED' AND expires_at>now()
                    """, gate.id());
                if (claimed == 1) {
                    return new Gate(gate.id(), "GRANTED", null);
                }
                db.update("UPDATE hitl_request SET status='EXPIRED' WHERE id=? AND status='APPROVED'", gate.id());
                return new Gate(gate.id(), "EXPIRED", null);
            }
            return gate;
        });
    }

    public void completed(UUID id, List<IntelligenceService.Evidence> evidence) {
        // 收据在重复推理时可以直接回放。若进程在外部调用中途死亡，保留 EXECUTING 供人工核对。
        db.update("UPDATE hitl_request SET status='CONSUMED',receipt=?::jsonb WHERE id=? AND status='EXECUTING'",
            Data.json(evidence), id);
    }

    public List<Pending> pending(Caller actor, UUID run) {
        boolean reviewer = actor.scopes().contains("review");
        return db.query("""
            SELECT id,run_id,tool_name,arguments,expires_at FROM hitl_request
            WHERE tenant=? AND run_id=? AND (? OR subject=?) AND status='PENDING' AND expires_at>now()
            ORDER BY created_at
            """, (rs, n) -> new Pending(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
            Data.parse(rs.getString(4)), rs.getTimestamp(5).toInstant()), actor.tenant(), run, reviewer, actor.user());
    }

    public void decide(Caller actor, UUID run, UUID id, boolean approved, String reason) {
        if (!actor.scopes().contains("review")) {
            throw Data.denied();
        }
        if (reason == null || reason.isBlank() || reason.length() > 300) {
            throw Data.bad("HITL_REASON");
        }
        tx.executeWithoutResult(t -> {
            String owner = lockOwner(run, actor.tenant(), id);
            if (actor.user().equals(owner)) {
                throw Data.denied();
            }
            var status = approved ? "APPROVED" : "REJECTED";
            int changed = db.update("""
                UPDATE hitl_request SET status=?,reason=?,decided_by=?,decided_at=now()
                WHERE id=? AND status='PENDING' AND expires_at>now()
                """, status, reason, actor.user(), id);
            if (changed == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "HITL_NOT_PENDING");
            }
            event(run, "approval_decided", id, status);
            flows.resume(run, actor.tenant(), owner);
        });
    }

    @Scheduled(fixedDelay = 30000)
    void expire() {
        var expired = db.query(
            "SELECT run_id,tenant,id FROM hitl_request WHERE status='PENDING' AND expires_at<=now() ORDER BY expires_at LIMIT 32",
            (rs, n) -> new Expiry(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)));
        for (var row : expired) {
            tx.executeWithoutResult(t -> {
                String owner = lockOwner(row.run(), row.tenant(), row.id());
                if (db.update(
                    "UPDATE hitl_request SET status='EXPIRED' WHERE id=? AND status='PENDING' AND expires_at<=now()",
                    row.id()) == 1) {
                    event(row.run(), "approval_expired", row.id(), "EXPIRED");
                    flows.resume(row.run(), row.tenant(), owner);
                }
            });
        }
    }

    private String lockOwner(UUID run, String tenant, UUID id) {
        return db.query("""
                SELECT f.owner_id FROM flow_instance f JOIN hitl_request h ON h.run_id=f.id
                WHERE f.id=? AND f.tenant=? AND h.id=? FOR UPDATE OF f
                """, (rs, n) -> rs.getString(1), run, tenant, id).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "HITL_NOT_FOUND"));
    }

    private void event(UUID run, String name, UUID id, String detail) {
        db.query("SELECT id FROM gw_run WHERE id=? FOR UPDATE", rs -> {
        }, run);
        db.update("INSERT INTO gw_event(run_id,event) VALUES (?,?::jsonb)", run, Data.json(
            Map.of("type", "CUSTOM", "name", name, "value", Map.of("approvalId", id, "detail", detail), "timestamp",
                System.currentTimeMillis())));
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
    private record Expiry(UUID run, String tenant, UUID id) {
    }
}
