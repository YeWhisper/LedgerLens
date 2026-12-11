package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceModels;
import cn.ledgerlens.intelligence.connector.TrustedConnections;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import static cn.ledgerlens.intelligence.IntelligenceService.*;

/**
 * 按租户和用户保存对话，组织近期问答、会话摘要和长期记忆供下一轮使用。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class MemoryStore {
    private static final com.knuddels.jtokkit.api.Encoding TOKENS =
        com.knuddels.jtokkit.Encodings.newLazyEncodingRegistry()
            .getEncoding(com.knuddels.jtokkit.api.EncodingType.CL100K_BASE);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final IntelligenceModels models;
    private final TrustedConnections http;
    private final Environment env;
    private final ObjectProvider<StringRedisTemplate> redis;

    public MemoryStore(JdbcTemplate db, TransactionTemplate tx, IntelligenceModels models, TrustedConnections http,
        Environment env, ObjectProvider<StringRedisTemplate> redis) {
        this.db = db;
        this.tx = tx;
        this.models = models;
        this.http = http;
        this.env = env;
        this.redis = redis;
    }

    public static String digest(String s) {
        try {
            return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Result existing(Caller c, UUID id, String hash) {
        var rows = db.query("SELECT request_hash,result FROM intel_turn WHERE tenant=? AND subject=? AND turn_id=?",
            (rs, n) -> {
                if (!hash.equals(rs.getString(1))) {
                    throw Data.bad("TURN_ID_CONFLICT");
                }
                return Data.JSON.convertValue(Data.parse(rs.getString(2)), Result.class);
            }, c.tenant(), c.user(), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Result save(Caller c, UUID session, UUID id, String agent, String hash, String q, Attempt attempt, Result result) {
        return tx.execute(status -> {
            if (attempt != null) {
                // 在保存对话的同一事务内核对租约，避免暂停前发出的模型回复覆盖恢复后的会话。
                var owned = db.queryForList("""
                    SELECT id FROM gw_run WHERE id=? AND tenant=? AND owner_id=? AND resume_epoch=?
                    AND attempt=? AND state='RUNNING' AND lease_until>now() FOR UPDATE
                    """, UUID.class, attempt.run(), c.tenant(), c.user(), attempt.epoch(), attempt.number());
                if (owned.isEmpty()) {
                    throw new cn.ledgerlens.flow.FlowTypes.PausedSignal();
                }
            }
            int inserted = db.update("""
                INSERT INTO intel_turn(tenant,subject,session_id,turn_id,agent,request_hash,question,result)
                VALUES(?,?,?,?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING
                """, c.tenant(), c.user(), session, id, agent, hash, q, Data.json(result));
            return inserted == 1 ? result : existing(c, id, hash);
        });
    }

    public Context load(Caller c, UUID session, String query) {
        String k = digest(Data.json(List.of(c.tenant(), c.user(), session)));
        Long revision = db.queryForObject(
            "SELECT coalesce(max(seq),0) FROM intel_turn WHERE tenant=? AND subject=? AND session_id=?", Long.class,
            c.tenant(), c.user(), session);
        String cache = "ledger:stm:" + k + ":" + revision;
        List<Turn> recent = null;
        if (cacheEnabled()) {
            try {
                var v = redis.getObject().opsForValue().get(cache);
                if (v != null) {
                    recent = List.of(Data.JSON.treeToValue(Data.parse(v), Turn[].class));
                }
            } catch (Exception failure) {
                FailureLog.warn(MemoryStore.class, failure, "Recent turn cache read failed, reading from database");
            }
        }
        if (recent == null) {
            recent = db.query("""
                SELECT seq,question,result FROM intel_turn WHERE tenant=? AND subject=? AND session_id=?
                  AND created_at>now()-interval '30 days' ORDER BY seq DESC LIMIT 8
                """, (rs, n) -> {
                var r = Data.JSON.convertValue(Data.parse(rs.getString(3)), Result.class);
                return new Turn(Data.cut(rs.getString(2), 640), Data.cut(r.text(), 720), r.entities(), r.intent(),
                    rs.getLong(1));
            }, c.tenant(), c.user(), session);
            if (cacheEnabled() && !recent.isEmpty()) {
                try {
                    redis.getObject().opsForValue().set(cache, Data.json(recent), Duration.ofMinutes(15));
                } catch (RuntimeException failure) {
                    FailureLog.warn(MemoryStore.class, failure, "Recent turn cache write failed");
                }
            }
        }
        int budget =
            Math.max(256, Math.min(16000, env.getProperty("ledger.intelligence.stm-tokens", Integer.class, 2400)));
        List<Turn> kept = new ArrayList<>();
        for (var turn : recent) {
            int cost = TOKENS.countTokensOrdinary(turn.question()) + TOKENS.countTokensOrdinary(turn.answer());
            if (cost > budget) {
                if (kept.isEmpty()) {
                    var q = TOKENS.encodeOrdinary(turn.question(), budget / 2).getTokens();
                    var a = TOKENS.encodeOrdinary(turn.answer(), budget - q.size()).getTokens();
                    kept.add(new Turn(TOKENS.decode(q), TOKENS.decode(a), turn.entities(), turn.intent(), turn.seq()));
                }
                break;
            }
            kept.add(turn);
            budget -= cost;
        }
        String summary = db.query("SELECT value FROM intel_summary WHERE tenant=? AND subject=? AND session_id=?",
            (rs, n) -> rs.getString(1), c.tenant(), c.user(), session).stream().findFirst().orElse("");
        Map<String, String> profile = new TreeMap<>();
        db.query("SELECT field_name,value FROM intel_profile WHERE tenant=? AND subject=?",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> profile.put(rs.getString(1), rs.getString(2)),
            c.tenant(), c.user());
        return new Context(summary, List.copyOf(kept), recall(c, query), Map.copyOf(profile));
    }

    private boolean cacheEnabled() {
        return env.getProperty("ledger.intelligence.redis-stm", Boolean.class, false);
    }

    private List<String> recall(Caller c, String q) {
        var scored = db.query("""
                SELECT fact,importance,extract(epoch FROM now()-created_at)/86400 FROM intel_memory
                WHERE tenant=? AND subject=? ORDER BY created_at DESC LIMIT 160
                """, (rs, n) -> Map.entry(rs.getString(1),
                KnowledgeSearch.similarity(q, rs.getString(1)) * rs.getDouble(2) / (1 + Math.max(0, rs.getDouble(3)) / 60)),
            c.tenant(), c.user());
        var out = new LinkedHashSet<String>();
        if (vectorEnabled()) {
            try {
                String v = embedding(c, q);
                out.addAll(db.query("""
                    SELECT fact FROM intel_memory WHERE tenant=? AND subject=? AND embedding IS NOT NULL
                    AND (embedding <=> ?::vector)<0.65 ORDER BY embedding <=> ?::vector LIMIT 4
                    """, (rs, n) -> rs.getString(1), c.tenant(), c.user(), v, v));
            } catch (RuntimeException failure) {
                FailureLog.warn(MemoryStore.class, failure, "Vector recall unavailable, using keyword recall");
            }
        }
        scored.stream().filter(e -> e.getValue() > 0.01).sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .limit(4).forEach(e -> out.add(e.getKey()));
        return out.stream().limit(5).toList();
    }

    private boolean vectorEnabled() {
        return env.getProperty("ledger.intelligence.vector", Boolean.class, false);
    }

    private String embedding(Caller c, String input) {
        var body = Map.of("model", env.getRequiredProperty("ledger.intelligence.embedding-model"), "input", input,
            "dimensions", 1024);
        var value = http.send("embedding", "/v1/embeddings", c, "POST", body, Map.of(), Duration.ofSeconds(8)).json()
            .at("/data/0/embedding");
        if (value.size() != 1024) {
            throw Data.unavailable("VECTOR_DIMENSION_MISMATCH");
        }
        for (var f : value) {
            if (!f.isNumber() || !Double.isFinite(f.doubleValue())) {
                throw Data.unavailable("INVALID_VECTOR");
            }
        }
        return value.toString();
    }

    // 先原子领取，再执行慢调用。即使进程宕机，过期租约也会让下一副本重新处理。
    @Scheduled(fixedDelayString = "${ledger.intelligence.enrich-delay:800}")
    public void enrichNext() {
        var jobs = db.query("""
            WITH pick AS (SELECT tenant,subject,turn_id FROM intel_turn
                WHERE enrich_status IN ('PENDING','WORKING') AND available_at<=now()
                ORDER BY seq LIMIT 1 FOR UPDATE SKIP LOCKED)
            UPDATE intel_turn t SET enrich_status='WORKING', attempts=t.attempts+1,
                available_at=now()+interval '120 seconds' FROM pick p
            WHERE (t.tenant,t.subject,t.turn_id)=(p.tenant,p.subject,p.turn_id) RETURNING t.*
            """, (rs, n) -> {
            var r = Data.parse(rs.getString("result"));
            return new Task(new Caller(rs.getString("tenant"), rs.getString("subject"), Set.of(), "memory"),
                rs.getObject("turn_id", UUID.class), rs.getObject("session_id", UUID.class), rs.getLong("seq"),
                rs.getString("question"), r.path("text").asText(), r.path("intent").asText(), rs.getInt("attempts"));
        });
        if (jobs.isEmpty()) {
            return;
        }
        Task t = jobs.get(0);
        try {
            enrich(t);
        } catch (RuntimeException ex) {
            FailureLog.warn(MemoryStore.class, ex, "Memory enrichment failed for turn {} attempt {}", t.id, t.attempt);
            db.update("""
                UPDATE intel_turn SET enrich_status=?,available_at=now()+interval '10 seconds'
                WHERE tenant=? AND subject=? AND turn_id=? AND attempts=?
                """, t.attempt >= 3 ? "FAILED" : "PENDING", t.caller.tenant(), t.caller.user(), t.id, t.attempt);
        }
    }

    private void enrich(Task t) {
        String extracted = models.ask(t.caller,
            "根据用户明确表达的信息返回 JSON {importance:0到1,fact:短事实,profile:{risk,occupation,interest,style}}。没有信息的字段省略。",
            t.question);
        JsonNode extraction = Data.JSON.createObjectNode();
        if (!extracted.isBlank()) {
            try {
                extraction = Data.parse(extracted);
            } catch (RuntimeException failure) {
                FailureLog.warn(MemoryStore.class, failure, "Memory extraction invalid, using text rules");
            }
        }
        Map<String, String> fields = new TreeMap<>();
        for (String f : List.of("risk", "occupation", "interest", "style", "age", "assets")) {
            if (extraction.path("profile").path(f).isTextual()) {
                fields.put(f, Data.cut(extraction.path("profile").path(f).asText(), 180));
            }
        }
        var p = Pattern.compile("我(?:的风险偏好是|偏好|是)(保守型|稳健型|激进型)").matcher(t.question);
        if (p.find()) {
            fields.put("risk", p.group(1));
        }
        String fact = Data.cut(extraction.path("fact").asText(t.question), 620);
        double score = Math.max(0, Math.min(1, extraction.path("importance").asDouble(fields.isEmpty() ? 0.25 : 0.9)));
        String vector = null;
        if (score >= 0.55 && vectorEnabled()) {
            try {
                vector = embedding(t.caller, fact);
            } catch (RuntimeException failure) {
                FailureLog.warn(MemoryStore.class, failure, "Embedding unavailable, retaining the source fact");
            }
        }
        String vec = vector;
        // 摘要只覆盖有界窗口内更早的完整轮次，保留新近原文和来源轮次。
        var old = db.query("""
                SELECT question,result->>'text' FROM intel_turn WHERE tenant=? AND subject=? AND session_id=? AND seq<=?
                ORDER BY seq DESC OFFSET 3 LIMIT 12
                """, (rs, n) -> Data.cut(rs.getString(1) + " → " + rs.getString(2), 300), t.caller.tenant(),
            t.caller.user(), t.session, t.seq);
        String summary =
            old.isEmpty() ? "" : models.ask(t.caller, "提炼历史中的实体、意图和关键决策，限500字，仅输出摘要。", Data.json(old));
        String compressed = Data.cut(summary.isBlank() ? String.join("；", old) : summary, 1200);
        tx.executeWithoutResult(s -> {
            int claim = db.update("""
                UPDATE intel_turn SET enrich_status='DONE' WHERE tenant=? AND subject=? AND turn_id=?
                AND enrich_status='WORKING' AND attempts=?
                """, t.caller.tenant(), t.caller.user(), t.id, t.attempt);
            if (claim == 0) {
                return;
            }
            if (score >= 0.55 && !fact.isBlank()) {
                db.update("""
                    INSERT INTO intel_memory(tenant,subject,turn_id,fact,importance) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, t.caller.tenant(), t.caller.user(), t.id, fact, score);
            }
            if (vec != null) {
                db.update("UPDATE intel_memory SET embedding=?::vector WHERE tenant=? AND subject=? AND turn_id=?", vec,
                    t.caller.tenant(), t.caller.user(), t.id);
            }
            fields.forEach((k, v) -> db.update("""
                INSERT INTO intel_profile(tenant,subject,field_name,value,source_seq) VALUES(?,?,?,?,?)
                ON CONFLICT(tenant,subject,field_name) DO UPDATE SET value=excluded.value,source_seq=excluded.source_seq
                WHERE intel_profile.source_seq<excluded.source_seq
                """, t.caller.tenant(), t.caller.user(), k, v, t.seq));
            if (!compressed.isBlank()) {
                db.update("""
                    INSERT INTO intel_summary(tenant,subject,session_id,value,source_seq) VALUES(?,?,?,?,?)
                    ON CONFLICT(tenant,subject,session_id) DO UPDATE SET value=excluded.value,source_seq=excluded.source_seq
                    WHERE intel_summary.source_seq<excluded.source_seq
                    """, t.caller.tenant(), t.caller.user(), t.session, compressed, t.seq);
            }
        });
    }

    /**
     * 摘要生成前保留的一轮问答，带有会话内的顺序号与已识别实体。
     */
    public record Turn(String question, String answer, Map<String, String> entities, String intent, long seq) {
    }

    /**
     * 本轮助手可读取的记忆，汇集摘要、近期对话、召回片段和用户偏好。
     */
    public record Context(String summary, List<Turn> recent, List<String> recall, Map<String, String> profile) {
    }

    /**
     * 后台补全记忆时领取的对话材料及其所属用户、会话和轮次。
     */
    record Task(Caller caller, UUID id, UUID session, long seq, String question, String answer, String intent,
                int attempt) {
    }
}
