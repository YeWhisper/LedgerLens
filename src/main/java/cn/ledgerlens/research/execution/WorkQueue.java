package cn.ledgerlens.research.execution;

import cn.ledgerlens.research.review.RunStore;
import cn.ledgerlens.shared.JsonCodec;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static cn.ledgerlens.research.Domain.Snapshot;
import static cn.ledgerlens.research.Domain.Workflow;

/**
 * 为后台任务分配租约，并在完成或失败写回时核对本次领取凭据。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class WorkQueue {
    static final int MAX_ATTEMPTS = 3;
    private final JdbcTemplate db;
    private final JsonCodec json;
    private final RunStore store;

    WorkQueue(JdbcTemplate db, JsonCodec json, RunStore store) {
        this.db = db;
        this.json = json;
        this.store = store;
    }

    @Transactional(rollbackFor = Exception.class)
    public Optional<Job> claim() {
        // SKIP LOCKED 使其他进程跳过正在领取的行。事务在模型调用前提交，不长时间占用连接。
        var picks = db.query("""
            SELECT r.id,r.tenant,r.owner_id,r.snapshot_id,r.question,r.workflow,r.status,r.attempts,s.payload
            FROM research_run r JOIN snapshot s ON s.tenant=r.tenant AND s.id=r.snapshot_id
            WHERE (r.status='QUEUED' AND r.available_at<=now()) OR (r.status='RUNNING' AND r.lease_until<=now())
            ORDER BY r.available_at,r.created_at,r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
            """, (rs, n) -> {
            UUID id = rs.getObject("id", UUID.class);
            int attempts = rs.getInt("attempts");
            if (rs.getString("status").equals("RUNNING")) {
                store.event(id, "LEASE_EXPIRED", "system", "attempt=" + attempts);
            }
            String workflow = rs.getString("workflow");
            return new Job(id, rs.getString("tenant"), rs.getString("owner_id"), rs.getObject("snapshot_id", UUID.class),
                rs.getString("question"), workflow == null ? null : Workflow.valueOf(workflow),
                json.read(rs.getString("payload"), Snapshot.class), attempts + 1);
        });
        if (picks.isEmpty()) {
            return Optional.empty();
        }
        Job job = picks.get(0);
        if (job.attempt() > MAX_ATTEMPTS) {
            db.update("UPDATE research_run SET status='FAILED',lease_until=NULL WHERE id=?", job.id());
            store.event(job.id(), "FAILED", "system", "ATTEMPTS_EXHAUSTED");
            return Optional.empty();
        }
        db.update("""
            UPDATE research_run SET status='RUNNING', attempts=?, lease_until=now()+interval '65 seconds' WHERE id=?
            """, job.attempt(), job.id());
        store.event(job.id(), "CLAIMED", "system", "attempt=" + job.attempt());
        return Optional.of(job);
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean finish(Job job, AgentEngine.Output out) {
        // attempts 充当 fencing token。租约超时或被第二个 worker 接管后，旧 worker 的结果写不进去。
        int changed = db.update("""
            UPDATE research_run SET status=?,result=?::jsonb,lease_until=NULL
            WHERE id=? AND status='RUNNING' AND attempts=? AND lease_until>clock_timestamp()
            """, out.state(), json.write(out.report()), job.id(), job.attempt());
        if (changed == 0) {
            return false;
        }
        for (String tool : out.tools()) {
            store.event(job.id(), "TOOL_EXECUTED", "agent", tool);
        }
        String route = out.model() == null ? "workflow=" + job.workflow() : "model=" + out.model();
        store.event(job.id(), out.state(), "system", "runtime=HarnessAgent, " + route
            + ", transcriptEntries=" + out.transcriptEntries() + ", policy=dispatch-v1");
        return true;
    }

    @Transactional(rollbackFor = Exception.class)
    public void fail(Job job) {
        boolean last = job.attempt() >= MAX_ATTEMPTS;
        int changed = db.update("""
            UPDATE research_run SET status=?,lease_until=NULL,available_at=now()+(? * interval '1 second')
            WHERE id=? AND status='RUNNING' AND attempts=? AND lease_until>clock_timestamp()
            """, last ? "FAILED" : "QUEUED", 2 * job.attempt(), job.id(), job.attempt());
        if (changed == 1) {
            store.event(job.id(), last ? "FAILED" : "RETRY_SCHEDULED", "system",
                "EXECUTION_ERROR attempt=" + job.attempt());
        }
    }

    /**
     * 本次领取的投研任务，携带原始快照、检查要求以及防止迟到写回的凭据。
     */
    public record Job(UUID id, String tenant, String owner, UUID snapshotId, String question, Workflow workflow, Snapshot snapshot,
               int attempt) {
    }
}
