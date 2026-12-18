package cn.ledgerlens.research.review;

import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.shared.InputPrivacy;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static cn.ledgerlens.research.Domain.*;

/**
 * 受理可重试的投研任务，并在同一事务中保存复核决定和对应的审计事件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class RunStore {
    private final ResearchRunMapper mapper;
    private final JsonCodec json;
    private final RunSignals signals;

    RunStore(ResearchRunMapper mapper, JsonCodec json, RunSignals signals) {
        this.signals = signals;
        this.mapper = mapper;
        this.json = json;
    }
    /**
     * 提交检查申请
     * @param actor 当前用户
     * @param key   申请编号
     * @param question 申请内容
     * @return 申请编号和是否重复提交
     */
    @Transactional(rollbackFor = Exception.class)
    public Ticket submit(Actor actor, String key, Question question) {
        // 验证申请编号格式
        if (!key.matches("[A-Za-z0-9._:-]{1,96}")) {
            throw Problem.bad("INVALID_REQUEST_KEY");
        }
        question.validateContext();
        String digest = fingerprint(json.write(question));
        // 锁覆盖“查重、容量检查、入队”整个事务。多副本同时受理也不会透支同一租户的队列配额。
        mapper.lockTenant(actor.tenant());
        // 检查申请是否已存在
        var existing = mapper.findSubmission(actor.tenant(), actor.subject(), key);
        if (existing != null) {
            if (!digest.equals(existing.getRequestHash())) {
                throw Problem.conflict("KEY_REUSED_WITH_DIFFERENT_INPUT");
            }
            return new Ticket(existing.getId(), true);
        }
        // 解析快照内容
        UUID snapshot = resolveSnapshot(actor, question);
        // 检查队列容量
        long active = mapper.activeCount(actor.tenant());
        if (active >= 100) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_QUEUE_FULL");
        }
        var run = ResearchRun.queued(actor, key, digest, snapshot, question);
        mapper.insert(run);
        event(run.getId(), "SUBMITTED", actor.subject(), "");

        // 通知队列
        signals.queued(RunSignals.Queue.RESEARCH);
        return new Ticket(run.getId(), false);
    }

    private UUID resolveSnapshot(Actor actor, Question q) {
        if (q.snapshotId() != null) {
            return mapper.snapshotId(actor.tenant(), q.snapshotId()).orElseThrow(Problem::missing);
        }
        // 追问沿用本人上一份结果的估值版本。其他审批人的读取权限不赋予借用上下文的权限。
        return mapper.previousSnapshot(actor.tenant(), actor.subject(), q.previousRunId()).orElseThrow(Problem::missing);
    }

    View view(Actor actor, UUID id) {
        var row = mapper.visibleRun(actor.tenant(), actor.subject(), actor.reviewer(), id).orElseThrow(Problem::missing);
        return new View(id, row.getSnapshotId(), row.getParentId(), row.getOwnerId(), row.getQuestion(),
            row.getStatus(), row.getAttempts(), row.getCreatedAt(),
            row.getResult() == null ? null : json.read(row.getResult(), JsonNode.class));
    }

    Evidence evidence(Actor actor, UUID id) {
        var run = view(actor, id);
        var row = mapper.evidence(actor.tenant(), run.snapshotId());
        return new Evidence(run.snapshotId(), row.importedBy(), row.createdAt(), json.read(row.payload(), Snapshot.class));
    }

    List<Pending> pending(Actor actor, UUID after, int limit) {
        if (!actor.reviewer()) {
            throw new Problem(HttpStatus.FORBIDDEN, "REVIEW_SCOPE_REQUIRED");
        }
        if (limit < 1 || limit > 100) {
            throw Problem.bad("INVALID_PAGE_SIZE");
        }
        return mapper.pending(actor.tenant(), actor.subject(), after, limit);
    }

    List<Event> timeline(Actor actor, UUID id) {
        var events = mapper.events(id, actor.tenant(), actor.subject(), actor.reviewer());
        if (events.isEmpty()) {
            // 无事件与报告不存在是两种情况，只在空时间线时补查可见性。
            view(actor, id);
        }
        return events;
    }

    @Transactional(rollbackFor = Exception.class)
    public View review(Actor actor, UUID id, Review review) {
        View run = view(actor, id);
        if (!actor.reviewer() || actor.subject().equals(run.owner())) {
            throw new Problem(HttpStatus.FORBIDDEN, "INDEPENDENT_REVIEWER_REQUIRED");
        }
        String state = review.decision() == Decision.APPROVE ? "APPROVED" : "REJECTED";
        if (mapper.decideDraft(actor.tenant(), id, state) == 0) {
            throw Problem.conflict("REPORT_NOT_IN_REVIEW");
        }
        event(id, state, actor.subject(), InputPrivacy.redact(review.reason(), 300));
        return view(actor, id);
    }

    public void event(UUID run, String kind, String actor, String detail) {
        mapper.appendEvent(run, kind, actor, detail);
    }

    private String fingerprint(String input) {
        try {

            //字节数组数据转化为十六进制字符串
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * 返回新建或重放的任务编号，让调用方识别重复提交。
     */
    record Ticket(UUID id, boolean replay) {
    }

    /**
     * 描述一份投研任务的归属、进度、报告和复核信息。
     */
    record View(UUID id, UUID snapshotId, UUID previousRunId, String owner, String question, String status,
                int attempts, Instant createdAt, JsonNode result) {
    }

    /**
     * 将报告使用的估值快照与导入人和导入时间关联起来。
     */
    record Evidence(UUID snapshotId, String importedBy, Instant importedAt, Snapshot snapshot) {
    }

    /**
     * 记录投研任务的一次状态变化及其顺序、时间和操作者。
     */
    record Event(long seq, Instant at, String kind, String actor, String detail) {
    }

    /**
     * 待复核列表中的任务编号、提交人和提交时间。
     */
    record Pending(UUID id, String owner, Instant createdAt) {
    }
}
