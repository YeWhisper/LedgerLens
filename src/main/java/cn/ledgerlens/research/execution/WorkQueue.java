package cn.ledgerlens.research.execution;

import cn.ledgerlens.research.review.RunStore;
import cn.ledgerlens.shared.JsonCodec;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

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
    private final WorkQueueMapper mapper;
    private final JsonCodec json;
    private final RunStore store;

    WorkQueue(WorkQueueMapper mapper, JsonCodec json, RunStore store) {
        this.mapper = mapper;
        this.json = json;
        this.store = store;
    }


    /**
     * 从数据库查看有没有任务 有则返回任务
     * @return 任务或者为空
     */
    @Transactional(rollbackFor = Exception.class)
    public Optional<Job> claim() {
        // SKIP LOCKED 使进程跳过正在进行事务的行。
        var row = mapper.lockNext();
        if (row == null) {
            return Optional.empty();
        }

        // 租约超时则放弃任务并记录超时
        // 租约就是一个 worker 拿到一个任务的时间
        if ("RUNNING".equals(row.status())) {
            store.event(row.id(), "LEASE_EXPIRED", "system", "attempt=" + row.attempts());
        }
        var workflow = row.workflow() == null ? null : Workflow.valueOf(row.workflow());
        var job = new Job(row.id(), row.tenant(), row.owner(), row.snapshotId(), row.question(), workflow,
            json.read(row.payload(), Snapshot.class), row.attempts() + 1);

        // 达到最大尝试 则放弃任务并记录失败
        if (job.attempt() > MAX_ATTEMPTS) {
            mapper.exhaust(job.id());
            store.event(job.id(), "FAILED", "system", "ATTEMPTS_EXHAUSTED");
            return Optional.empty();
        }
        // 启动本次尝试
        mapper.startAttempt(job.attempt(), job.id());
        store.event(job.id(), "CLAIMED", "system", "attempt=" + job.attempt());
        return Optional.of(job);
    }

    /**
     * 完成任务写回结果到数据库
     * @param job
     * @param out
     * @return
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean finish(Job job, AgentEngine.Output out) {
        // attempts 充当 fencing token。租约超时或被第二个 worker 接管后，旧 worker 的结果写不进去。
        int changed = mapper.finish(out.state(), json.write(out.report()), job.id(), job.attempt());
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
        int changed = mapper.retryOrFail(last ? "FAILED" : "QUEUED", 2 * job.attempt(), job.id(), job.attempt());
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
