package cn.ledgerlens.research.review;

import cn.ledgerlens.shared.InputPrivacy;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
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
    private final JdbcTemplate db;
    private final JsonCodec json;

    RunStore(JdbcTemplate db, JsonCodec json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(rollbackFor = Exception.class)
    public Ticket submit(Actor actor, String key, Question question) {
        if (!key.matches("[A-Za-z0-9._:-]{1,96}")) {
            throw Problem.bad("INVALID_REQUEST_KEY");
        }
        question.validateContext();
        String digest = fingerprint(json.write(question));
        // 锁覆盖“查重、容量检查、入队”整个事务。多副本同时受理也不会透支同一租户的队列配额。
        // 获取事务级排他咨询锁
        // 一旦获取成功，会一直持有到当前事务提交（COMMIT）或回滚（ROLLBACK）时自动释放，
        // 无需手动解锁。在锁被释放前，其他尝试获取同一个 key 排他锁的事务将会阻塞等待。
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 17))", rs -> {
        }, actor.tenant());
        var existing = db.query("""
            SELECT id,request_hash FROM research_run WHERE tenant=? AND owner_id=? AND request_key=?
            """, (rs, n) -> {
            if (!digest.equals(rs.getString(2))) {
                throw Problem.conflict("KEY_REUSED_WITH_DIFFERENT_INPUT");
            }
            return new Ticket(rs.getObject(1, UUID.class), true);
        }, actor.tenant(), actor.subject(), key);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        UUID snapshot = resolveSnapshot(actor, question);
        int active = db.queryForObject("""
            SELECT count(*) FROM research_run WHERE tenant=? AND status IN ('QUEUED','RUNNING')
            """, Integer.class, actor.tenant());
        if (active >= 100) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_QUEUE_FULL");
        }
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO research_run(id,tenant,owner_id,request_key,request_hash,snapshot_id,parent_id,question,workflow,status)
                VALUES(?,?,?,?,?,?,?,?,?,'QUEUED')
                """, id, actor.tenant(), actor.subject(), key, digest, snapshot, question.previousRunId(),
            InputPrivacy.redact(question.question(), 1500),
            question.workflow() == null ? null : question.workflow().name());
        event(id, "SUBMITTED", actor.subject(), "");
        return new Ticket(id, false);
    }

    private UUID resolveSnapshot(Actor actor, Question q) {
        if (q.snapshotId() != null) {
            return db.query("SELECT id FROM snapshot WHERE tenant=? AND id=?", (rs, n) -> rs.getObject(1, UUID.class),
                actor.tenant(), q.snapshotId()).stream().findFirst().orElseThrow(Problem::missing);
        }
        // 追问沿用本人上一份结果的估值版本。其他审批人的读取权限不赋予借用上下文的权限。
        return db.query("""
                SELECT snapshot_id FROM research_run WHERE tenant=? AND owner_id=? AND id=?
                AND status IN ('DRAFT','APPROVED','REJECTED','NEEDS_INPUT')
                """, (rs, n) -> rs.getObject(1, UUID.class), actor.tenant(), actor.subject(), q.previousRunId()).stream()
            .findFirst().orElseThrow(Problem::missing);
    }

    View view(Actor actor, UUID id) {
        return db.query("""
            SELECT * FROM research_run WHERE id=? AND tenant=? AND (owner_id=? OR ?)
            """, (rs, n) -> {
            String result = rs.getString("result");
            return new View(id, rs.getObject("snapshot_id", UUID.class), rs.getObject("parent_id", UUID.class),
                rs.getString("owner_id"), rs.getString("question"), rs.getString("status"), rs.getInt("attempts"),
                rs.getTimestamp("created_at").toInstant(), result == null ? null : json.read(result, JsonNode.class));
        }, id, actor.tenant(), actor.subject(), actor.reviewer()).stream().findFirst().orElseThrow(Problem::missing);
    }

    Evidence evidence(Actor actor, UUID id) {
        var run = view(actor, id);
        return db.queryForObject("SELECT imported_by, created_at, payload FROM snapshot WHERE tenant=? AND id=?",
            (rs, n) -> new Evidence(run.snapshotId(), rs.getString(1), rs.getTimestamp(2).toInstant(),
                json.read(rs.getString(3), Snapshot.class)), actor.tenant(), run.snapshotId());
    }

    List<Pending> pending(Actor actor, UUID after, int limit) {
        if (!actor.reviewer()) {
            throw new Problem(HttpStatus.FORBIDDEN, "REVIEW_SCOPE_REQUIRED");
        }
        if (limit < 1 || limit > 100) {
            throw Problem.bad("INVALID_PAGE_SIZE");
        }
        return db.query("""
                SELECT id,owner_id,created_at FROM research_run
                WHERE tenant=? AND status='DRAFT' AND owner_id<>?
                  AND (?::uuid IS NULL OR (created_at,id) >
                      (SELECT created_at,id FROM research_run WHERE tenant=? AND id=?))
                ORDER BY created_at,id LIMIT ?
                """, (rs, n) -> new Pending(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant()),
            actor.tenant(), actor.subject(), after, actor.tenant(), after, limit);
    }

    List<Event> timeline(Actor actor, UUID id) {
        // 轮询时间线只需事件列。LEFT JOIN 保留“报告可见，但暂时没有事件”的情况。
        return db.query("""
            SELECT e.seq, e.at, e.kind, e.actor, e.detail
            FROM research_run r LEFT JOIN run_event e ON e.run_id = r.id
            WHERE r.id = ? AND r.tenant = ? AND (r.owner_id = ? OR ?)
            ORDER BY e.seq
            """, rs -> {
                if (!rs.next()) {
                    throw Problem.missing();
                }
                if (rs.getObject("seq") == null) {
                    return List.<Event>of();
                }
                var events = new ArrayList<Event>();
                do {
                    events.add(new Event(rs.getLong("seq"), rs.getTimestamp("at").toInstant(),
                        rs.getString("kind"), rs.getString("actor"), rs.getString("detail")));
                } while (rs.next());
                return events;
            }, id, actor.tenant(), actor.subject(), actor.reviewer());
    }

    @Transactional(rollbackFor = Exception.class)
    public View review(Actor actor, UUID id, Review review) {
        View run = view(actor, id);
        if (!actor.reviewer() || actor.subject().equals(run.owner())) {
            throw new Problem(HttpStatus.FORBIDDEN, "INDEPENDENT_REVIEWER_REQUIRED");
        }
        String state = review.decision() == Decision.APPROVE ? "APPROVED" : "REJECTED";
        if (db.update("UPDATE research_run SET status=? WHERE id=? AND tenant=? AND status='DRAFT'", state, id,
            actor.tenant()) == 0) {
            throw Problem.conflict("REPORT_NOT_IN_REVIEW");
        }
        event(id, state, actor.subject(), InputPrivacy.redact(review.reason(), 300));
        return view(actor, id);
    }

    public void event(UUID run, String kind, String actor, String detail) {
        db.update("INSERT INTO run_event(run_id,kind,actor,detail) VALUES(?,?,?,?)", run, kind, actor, detail);
    }

    private String fingerprint(String input) {
        try {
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
