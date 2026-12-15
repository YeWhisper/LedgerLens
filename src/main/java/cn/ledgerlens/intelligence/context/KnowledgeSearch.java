package cn.ledgerlens.intelligence.context;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.connector.TrustedConnections;
import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLogger;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

import static cn.ledgerlens.intelligence.IntelligenceService.Caller;

/**
 * 在调用者有权使用的知识源中检索问题，返回带出处的命中片段。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class KnowledgeSearch {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}]+");
    private final TrustedConnections http;
    private final BizLogger logs;

    public KnowledgeSearch(TrustedConnections http, BizLogger logs) {
        this.http = http;
        this.logs = logs;
    }

    static double similarity(String query, String document) {
        return similarity(tokens(query), tokens(document));
    }

    private static double similarity(Set<String> q, Set<String> doc) {
        if (q.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (var token : q) {
            if (doc.contains(token)) {
                n++;
            }
        }
        return n / Math.sqrt(q.size() * Math.max(1., doc.size()));
    }

    private static Set<String> tokens(String text) {
        Set<String> set = new HashSet<>();
        var m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            if (w.length() > 1 && Character.UnicodeScript.of(w.charAt(0)) == Character.UnicodeScript.HAN) {
                for (int i = 0; i + 1 < w.length(); i++) {
                    set.add(w.substring(i, i + 2));
                }
            } else {
                set.add(w);
            }
        }
        return set;
    }

    /** 在已确认版本的制度内检索，优先明确条号和追问，再参考证券变动与上一轮条款。 */
    List<Hit> policy(JsonNode documents, String question, String context, List<String> previous) {
        var query = tokens(question);
        var subject = tokens(context);
        var hits = new ArrayList<Hit>();
        for (var doc : documents) {
            String source = doc.path("source").asText("");
            String title = doc.path("title").asText("");
            String text = doc.path("text").asText("");
            if (source.isBlank() || title.isBlank() || text.isBlank() || text.length() > 1800) {
                continue;
            }
            var terms = tokens(title + " " + text + " " + String.join(" ", Data.strings(doc.path("tags"))));
            double score = similarity(query, terms) + 0.25 * similarity(subject, terms);
            if (question.contains(source)) {
                score += 2;
            }
            int last = previous.indexOf(source);
            if (last >= 0) {
                score += 0.04 / (last + 1);
            }
            if (score > 0) {
                hits.add(new Hit(title, text, source, score));
            }
        }
        var ranked = hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(Hit::source)).limit(3).toList();
        logs.record(BizEvent.Layer.KNOWLEDGE, "policy", "ok", Map.of("hits", Integer.toString(ranked.size())));
        return ranked;
    }

    public List<Hit> search(Map<String, JsonNode> sources, List<String> chosen, Caller caller, String query,
        List<String> tags) {
        var hits = new ArrayList<Hit>();
        for (String key : chosen) {
            JsonNode def = sources.get(key);
            if (def == null) {
                throw Data.unavailable("KNOWLEDGE_ASSET_MISSING");
            }
            if (!caller.scopes().containsAll(Data.strings(def.path("requiredScopes")))) {
                throw Data.denied();
            }
            String provider = def.path("provider").asText("LOCAL");
            JsonNode docs;
            if (provider.equals("LOCAL")) {
                docs = def.path("documents");
            } else {
                String path = def.path("path").asText("/api/v1/indices/rag/index/retrieve");
                var body = new LinkedHashMap<String, Object>();
                body.put("query", query);
                if (provider.equals("BAILIAN")) {
                    body.put("index_id", def.path("indexId").asText());
                    body.put("top_k", 8);
                } else if (Set.of("DIANJIN", "CUSTOM").contains(provider)) {
                    body.put("topK", 8);
                    body.put("tags", tags);
                } else {
                    throw Data.bad("UNSUPPORTED_KNOWLEDGE_PROVIDER");
                }
                var data = http.send(def.path("connection").asText(), path, caller, "POST", body, Map.of(),
                    Duration.ofSeconds(12)).json();
                docs = data.at(def.path("resultPointer").asText(provider.equals("BAILIAN") ? "/data/nodes" : "/hits"));
                if (!docs.isArray()) {
                    throw Data.unavailable("KNOWLEDGE_SCHEMA_MISMATCH");
                }
            }
            for (var doc : docs) {
                var docTags = Data.strings(doc.has("tags") ? doc.path("tags") : doc.at("/metadata/tags"));
                if (!tags.isEmpty() && !docTags.containsAll(tags)) {
                    continue;
                }
                String text = doc.path("text").asText(), title =
                    doc.path("title").asText(doc.at("/metadata/doc_name").asText(""));
                String ref = doc.path("source").asText(doc.at("/metadata/doc_id").asText(doc.path("id").asText("")));
                if (ref.isEmpty()) {
                    ref = key + "#" + Integer.toHexString(text.hashCode());
                }
                double score = similarity(query, title + " " + text + " " + String.join(" ", docTags));
                if (!provider.equals("LOCAL")) {
                    score += Math.max(0, Math.min(1, doc.path("score").asDouble(0.1)));
                }
                if (score > 0 && !text.isBlank()) {
                    hits.add(new Hit(title, Data.cut(text, 1800), ref, score));
                }
            }
        }
        var ranked = new LinkedHashMap<String, Hit>();
        hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::source))
            .forEach(h -> ranked.putIfAbsent(h.source(), h));
        logs.record(BizEvent.Layer.KNOWLEDGE, "retrieve", "ok", Map.of("hits", Integer.toString(ranked.size())));
        return ranked.values().stream().limit(5).toList();
    }

    /**
     * 一条检索命中，保留标题、文本、来源和排序分数。
     */
    public record Hit(String title, String text, String source, double score) {
    }
}
