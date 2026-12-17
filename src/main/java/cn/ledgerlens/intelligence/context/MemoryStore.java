package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceModels;
import cn.ledgerlens.intelligence.connector.TrustedConnections;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;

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
    private static final Duration CACHE_TIMEOUT = Duration.ofMillis(250);
    private static final TypeReference<Map<String, String>> PROFILE_TYPE = new TypeReference<>() { };
    private final ReactiveStringRedisTemplate contextCache;
    private final MemoryMapper mapper;
    private final TransactionTemplate tx;
    private final IntelligenceModels models;
    private final TrustedConnections http;
    private final Environment env;
    private final ObjectProvider<StringRedisTemplate> redis;

    public MemoryStore(MemoryMapper mapper, TransactionTemplate tx, IntelligenceModels models, TrustedConnections http,
        Environment env, ObjectProvider<StringRedisTemplate> redis) {
        this(mapper, tx, models, http, env, redis, null);
    }

    @Autowired
    public MemoryStore(MemoryMapper mapper, TransactionTemplate tx, IntelligenceModels models, TrustedConnections http,
        Environment env, ObjectProvider<StringRedisTemplate> redis, @Nullable ReactiveStringRedisTemplate contextCache) {
        this.contextCache = env.getProperty("ledger.intelligence.redis-context", Boolean.class, false)
            ? contextCache : null;
        this.mapper = mapper;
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
        var saved = mapper.existing(c.tenant(), c.user(), id);
        if (saved == null) {
            return null;
        }
        if (!hash.equals(saved.hash())) {
            throw Data.bad("TURN_ID_CONFLICT");
        }
        return Data.JSON.convertValue(Data.parse(saved.result()), Result.class);
    }

    public Result save(Caller c, UUID session, UUID id, String agent, String hash, String q, Attempt attempt, Result result) {
        return tx.execute(status -> {
            if (attempt != null) {
                // 在保存对话的同一事务内核对租约，避免暂停前发出的模型回复覆盖恢复后的会话。
                var owned = mapper.lockAttempt(attempt.run(), c.tenant(), c.user(), attempt.epoch(),
                    attempt.number());
                if (owned == null) {
                    throw new cn.ledgerlens.flow.FlowTypes.PausedSignal();
                }
            }
            int inserted = mapper.insertTurn(c.tenant(), c.user(), session, id, agent, hash, q, Data.json(result));
            return inserted == 1 ? result : existing(c, id, hash);
        });
    }

    public Context load(Caller c, UUID session, String query) {
        String k = digest(Data.json(List.of(c.tenant(), c.user(), session)));
        // 各项提取异步提交，单靠最新对话序号无法识别稍后到达的摘要和画像。
        var versions = contextCache == null ? null : mapper.revisions(c.tenant(), c.user(), session);
        long revision = versions == null ? mapper.revision(c.tenant(), c.user(), session) : versions.turn();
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
            recent = mapper.recent(c.tenant(), c.user(), session).stream().map(row -> {
                var result = Data.JSON.convertValue(Data.parse(row.result()), Result.class);
                return new Turn(Data.cut(row.question(), 640), Data.cut(result.text(), 720), result.entities(),
                    result.intent(), row.seq());
            }).toList();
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
        var details = details(c, session, versions);
        return new Context(details.summary(), List.copyOf(kept), recall(c, query), details.profile());
    }

    /** 按来源版本读取缓存，旧请求的迟到回填只会写入旧键，由过期时间清理。 */
    private Details details(Caller c, UUID session, MemoryMapper.Revisions versions) {
        if (versions == null) {
            return new Details(mapper.summary(c.tenant(), c.user(), session).orElse(""), profile(c));
        }
        String user = digest(Data.json(List.of(c.tenant(), c.user())));
        String prefix = "ledger:context:{" + user + "}:";
        String summaryKey = prefix + "summary:" + session + ":" + versions.summary();
        String profileKey = prefix + "profile:" + digest(versions.profile());
        String summary;
        Map<String, String> fields;
        try {
            var cached = contextCache.opsForValue().multiGet(List.of(summaryKey, profileKey))
                .blockOptional(CACHE_TIMEOUT).orElseThrow();
            summary = cached.get(0);
            fields = cached.get(1) == null ? null : Map.copyOf(Data.JSON.readValue(cached.get(1), PROFILE_TYPE));
        } catch (Exception failure) {
            FailureLog.warn(MemoryStore.class, failure, "Context cache unavailable, reading from database");
            return new Details(mapper.summary(c.tenant(), c.user(), session).orElse(""), profile(c));
        }

        boolean missingSummary = summary == null;
        boolean missingProfile = fields == null;
        if (missingSummary) {
            summary = mapper.summary(c.tenant(), c.user(), session).orElse("");
        }
        if (missingProfile) {
            fields = profile(c);
        }
        try {
            if (missingSummary || missingProfile) {
                var values = contextCache.opsForValue();
                Mono.when(missingSummary ? values.set(summaryKey, summary, Duration.ofMinutes(15)) : Mono.empty(),
                    missingProfile ? values.set(profileKey, Data.json(fields), Duration.ofMinutes(30)) : Mono.empty())
                    .block(CACHE_TIMEOUT);
            }
        } catch (RuntimeException failure) {
            FailureLog.warn(MemoryStore.class, failure, "Context cache fill failed, retaining database values");
        }
        return new Details(summary, fields);
    }

    private Map<String, String> profile(Caller c) {
        Map<String, String> fields = new TreeMap<>();
        mapper.profile(c.tenant(), c.user()).forEach(row -> fields.put(row.field(), row.value()));
        return Map.copyOf(fields);
    }

    /** 指定会话的摘要和同一用户跨会话共享的画像。 */
    private record Details(String summary, Map<String, String> profile) {
    }

    private boolean cacheEnabled() {
        return env.getProperty("ledger.intelligence.redis-stm", Boolean.class, false);
    }

    private List<String> recall(Caller c, String q) {
        var scored = mapper.recall(c.tenant(), c.user()).stream().map(row -> Map.entry(row.fact(),
            KnowledgeSearch.similarity(q, row.fact()) * row.importance() / (1 + Math.max(0, row.ageDays()) / 60)));
        var out = new LinkedHashSet<String>();
        if (vectorEnabled()) {
            try {
                String v = embedding(c, q);
                out.addAll(mapper.nearest(c.tenant(), c.user(), v));
            } catch (RuntimeException failure) {
                FailureLog.warn(MemoryStore.class, failure, "Vector recall unavailable, using keyword recall");
            }
        }
        scored.filter(e -> e.getValue() > 0.01).sorted(Map.Entry.<String, Double>comparingByValue().reversed())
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
        var row = mapper.claim();
        if (row == null) {
            return;
        }
        var result = Data.parse(row.result());
        Task t = new Task(new Caller(row.tenant(), row.subject(), Set.of(), "memory"), row.turnId(),
            row.sessionId(), row.seq(), row.question(), result.path("text").asText(), result.path("intent").asText(),
            row.attempts());
        try {
            enrich(t);
        } catch (RuntimeException ex) {
            FailureLog.warn(MemoryStore.class, ex, "Memory enrichment failed for turn {} attempt {}", t.id, t.attempt);
            mapper.retry(t.attempt >= 3 ? "FAILED" : "PENDING", t.caller.tenant(), t.caller.user(), t.id, t.attempt);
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
        var old = mapper.history(t.caller.tenant(), t.caller.user(), t.session, t.seq).stream()
            .map(row -> Data.cut(row.question() + " → " + row.answer(), 300)).toList();
        String summary =
            old.isEmpty() ? "" : models.ask(t.caller, "提炼历史中的实体、意图和关键决策，限500字，仅输出摘要。", Data.json(old));
        String compressed = Data.cut(summary.isBlank() ? String.join("；", old) : summary, 1200);
        tx.executeWithoutResult(s -> {
            int claim = mapper.complete(t.caller.tenant(), t.caller.user(), t.id, t.attempt);
            if (claim == 0) {
                return;
            }
            if (score >= 0.55 && !fact.isBlank()) {
                mapper.saveFact(t.caller.tenant(), t.caller.user(), t.id, fact, score);
            }
            if (vec != null) {
                mapper.saveVector(vec, t.caller.tenant(), t.caller.user(), t.id);
            }
            fields.forEach((k, v) -> mapper.updateProfile(t.caller.tenant(), t.caller.user(), k, v, t.seq));
            if (!compressed.isBlank()) {
                mapper.updateSummary(t.caller.tenant(), t.caller.user(), t.session, compressed, t.seq);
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
