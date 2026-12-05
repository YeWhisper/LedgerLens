package cn.ledgerlens.research;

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
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static cn.ledgerlens.research.Domain.*;

@Service
class RunStore {
    private final JdbcTemplate db;
    private final JsonCodec json;

    RunStore(JdbcTemplate db, JsonCodec json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    public Ticket submit(Actor actor, String key, Question question) {
        if (!key.matches("[A-Za-z0-9._:-]{1,96}"))
            throw Problem.bad("INVALID_REQUEST_KEY");
        question.validateContext();
        String digest = fingerprint(json.write(question));
        // 锁覆盖“查重、容量检查、入队”整个事务。多副本同时受理也不会透支同一租户的队列配额。
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 17))", rs -> {
        }, actor.tenant());
        var existing = db.query("""
            SELECT id,request_hash FROM research_run WHERE tenant=? AND owner_id=? AND request_key=?
            """, (rs, n) -> {
            if (!digest.equals(rs.getString(2)))
                throw Problem.conflict("KEY_REUSED_WITH_DIFFERENT_INPUT");
            return new Ticket(rs.getObject(1, UUID.class), true);
        }, actor.tenant(), actor.subject(), key);
        if (!existing.isEmpty())
            return existing.get(0);
        UUID snapshot = resolveSnapshot(actor, question);
        int active = db.queryForObject("""
            SELECT count(*) FROM research_run WHERE tenant=? AND status IN ('QUEUED','RUNNING')
            """, Integer.class, actor.tenant());
        if (active >= 100)
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "TENANT_QUEUE_FULL");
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
        if (!actor.reviewer())
            throw new Problem(HttpStatus.FORBIDDEN, "REVIEW_SCOPE_REQUIRED");
        if (limit < 1 || limit > 100)
            throw Problem.bad("INVALID_PAGE_SIZE");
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
        view(actor, id);
        return db.query("SELECT * FROM run_event WHERE run_id=? ORDER BY seq",
            (rs, n) -> new Event(rs.getLong("seq"), rs.getTimestamp("at").toInstant(), rs.getString("kind"),
                rs.getString("actor"), rs.getString("detail")), id);
    }

    @Transactional
    public View review(Actor actor, UUID id, Review review) {
        View run = view(actor, id);
        if (!actor.reviewer() || actor.subject().equals(run.owner())) {
            throw new Problem(HttpStatus.FORBIDDEN, "INDEPENDENT_REVIEWER_REQUIRED");
        }
        String state = review.decision() == Decision.APPROVE ? "APPROVED" : "REJECTED";
        if (db.update("UPDATE research_run SET status=? WHERE id=? AND tenant=? AND status='DRAFT'", state, id,
            actor.tenant()) == 0)
            throw Problem.conflict("REPORT_NOT_IN_REVIEW");
        event(id, state, actor.subject(), InputPrivacy.redact(review.reason(), 300));
        return view(actor, id);
    }

    void event(UUID run, String kind, String actor, String detail) {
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

    record Ticket(UUID id, boolean replay) {
    }

    record View(UUID id, UUID snapshotId, UUID previousRunId, String owner, String question, String status,
                int attempts, Instant createdAt, JsonNode result) {
    }

    record Evidence(UUID snapshotId, String importedBy, Instant importedAt, Snapshot snapshot) {
    }

    record Event(long seq, Instant at, String kind, String actor, String detail) {
    }

    record Pending(UUID id, String owner, Instant createdAt) {
    }
}
