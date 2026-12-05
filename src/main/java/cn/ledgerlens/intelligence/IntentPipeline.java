package cn.ledgerlens.intelligence;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

final class IntentPipeline {
    private static final Map<String, Pattern> ENTITIES =
        Map.of("stock", Pattern.compile("(?<![0-9])(?:[0-9]{6})(?![0-9])"), "amount",
            Pattern.compile("[0-9]+(?:\\.[0-9]+)?\\s*(?:亿元|万元|万|元|美元)"), "date",
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}|今天|昨天|上周|本月|上季度"), "percent",
            Pattern.compile("[0-9]+(?:\\.[0-9]+)?\\s*[%％]"));

    static Route route(JsonNode config, String question, Map<String, String> previous,
        BiFunction<String, String, String> ask) {
        Map<String, String> entities = new LinkedHashMap<>();
        String query = question.strip();
        if (config.path("ner").asBoolean(true)) {
            ENTITIES.forEach((key, p) -> {
                var m = p.matcher(question);
                if (m.find())
                    entities.put(key, m.group());
            });
            Data.fields(config.path("dictionary")).entrySet().stream().filter(e -> question.contains(e.getKey()))
                .max(Comparator.comparingInt(e -> e.getKey().length())).ifPresent(e -> {
                    entities.put("company", e.getKey());
                    entities.putIfAbsent("stock", e.getValue().asText());
                });
        }
        if (config.path("rewrite").asBoolean(true)) {
            String ref = previous.get("company");
            if (ref != null && (query.contains("它") || query.contains("那家"))) {
                query = query.replace("它", ref).replace("那家", ref);
                previous.forEach(entities::putIfAbsent);
            }
            for (var entry : Data.fields(config.path("synonyms")).entrySet())
                query = query.replace(entry.getKey(), entry.getValue().asText());
            if (config.path("llmRewrite").asBoolean(false)) {
                String normalized = ask.apply("基于原问题改写歧义，保留事实与金融实体，仅返回问题正文。", query);
                if (!normalized.isBlank())
                    query = Data.cut(normalized, 4000);
            }
        }
        var leaves = new ArrayList<Leaf>();
        flatten(config.path("nodes"), "", List.of(), 0, leaves);
        Leaf winner = null;
        String method = "PLANNER";
        if (config.path("classify").asBoolean(true)) {
            if (config.path("llmClassify").asBoolean(false) && !leaves.isEmpty()) {
                String label = ask.apply("只返回最匹配的意图 ID；无匹配返回 NONE：" + Data.json(leaves), query).strip();
                winner = leaves.stream().filter(l -> l.id.equals(label)).findFirst().orElse(null);
                if (winner != null)
                    method = "MODEL_TREE";
            }
            if (winner == null) {
                final String rewritten = query;
                winner = leaves.stream().filter(l -> l.terms.stream().anyMatch(rewritten::contains)).max(
                    Comparator.comparingInt(Leaf::priority)
                        .thenComparingInt(l -> (int)l.terms.stream().filter(rewritten::contains).count())).orElse(null);
                if (winner != null)
                    method = "RULE_TREE";
            }
        }
        return new Route(query, Map.copyOf(entities), winner == null ? "unclassified" : winner.id, method,
            winner == null || !config.path("mapSkills").asBoolean(true) ? List.of() : winner.skills);
    }

    private static void flatten(JsonNode nodes, String parent, List<String> inherited, int depth, List<Leaf> out) {
        if (depth > 8 || nodes.size() > 128 || out.size() > 256)
            throw Data.bad("INTENT_TREE_LIMIT");
        for (var node : nodes) {
            String id = node.path("id").asText();
            if (!id.matches("[a-zA-Z0-9_-]{1,64}"))
                throw Data.bad("INVALID_INTENT_ID");
            String path = parent.isEmpty() ? id : parent + "." + id;
            var terms = new ArrayList<>(inherited);
            terms.addAll(Data.strings(node.path("terms")));
            if (node.path("skills").size() > 0)
                out.add(new Leaf(path, List.copyOf(terms), Data.strings(node.path("skills")),
                    node.path("priority").asInt()));
            flatten(node.path("children"), path, terms, depth + 1, out);
        }
    }

    record Route(String rewritten, Map<String, String> entities, String intent, String source, List<String> skills) {
    }

    record Leaf(String id, List<String> terms, List<String> skills, int priority) {
    }
}
