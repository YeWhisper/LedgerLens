package cn.ledgerlens.ops.asset;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/**
 * 在配置保存和发布前检查资产标识、类型和配置内容。
 * 只接收声明式配置。端点凭据在部署环境配置，版本库可安全地比较、回放和导出。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class AssetRules {
    private static final Pattern INTENT_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final int MAX_INTENT_DEPTH = 8;
    private static final int MAX_INTENT_SIBLINGS = 128;
    private static final int MAX_INTENT_RULES = 256;
    static final Set<String> TYPES =
        Set.of("AGENT", "SKILL", "TOOL", "INTENT", "MODEL", "GATEWAY", "WORKFLOW", "KNOWLEDGE");
    private static final com.fasterxml.jackson.databind.ObjectMapper PLAN_READER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    private AssetRules() {
    }

    static void identity(String type, String key) {
        require(TYPES.contains(type) && key != null && key.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,95}"), "ASSET_ID");
    }

    static void validate(String type, String key, JsonNode value) {
        identity(type, key);
        require(value != null && value.isObject() && value.size() > 0 && value.toString().length() <= 56000,
            "INVALID_CONFIG");
        rejectSecrets(value, 0);
        switch (type) {
            case "GATEWAY" -> {
                int warn = integer(value, "warnAt", 30, 1, 10000);
                integer(value, "blockAt", 80, warn, 10000);
                strings(value, "allowSubjects");
                array(value, "rules", true);
                for (var r : value.path("rules")) {
                    nonBlank(r, "contains");
                    integer(r, "score", -1, 1, 1000);
                }
            }
            case "MODEL" -> {
                nonBlank(value, "modelName");
                integer(value, "maxTokens", 512, 1, 128000);
                temperature(value, "temperature");
            }
            case "AGENT" -> {
                nonBlank(value, "systemPrompt");
                strings(value, "skills");
                strings(value, "requiredScopes");
                integer(value, "maxIters", 4, 1, 32);
                if (value.has("answerMaxTokens") || value.has("answerTemperature")) {
                    require("assistant".equals(key), "ASSISTANT_SETTINGS_ONLY");
                    integer(value, "answerMaxTokens", 4096, 1, 4096);
                    temperature(value, "answerTemperature");
                }
                if (value.has("mountedWorkflow")) {
                    identity("WORKFLOW", value.path("mountedWorkflow").asText());
                }
                if (value.has("permission")) {
                    oneOf(value, "permission", "FILTER", "REJECT", "NONE");
                }
            }
            case "INTENT" -> validateIntentTree(value);
            case "WORKFLOW" -> {
                // 发布前走一次真正的 Plan 构造器；运行时和管理台共用拓扑、轮数和命名约束。
                try {
                    PLAN_READER.convertValue(value, cn.ledgerlens.flow.FlowTypes.Plan.class);
                } catch (IllegalArgumentException ex) {
                    throw new ResponseStatusException(BAD_REQUEST, "INVALID_WORKFLOW_PLAN", ex);
                }
            }
            case "SKILL" -> {
                oneOf(value, "kind", "JAVA", "YAML", "MARKDOWN", "TOOL", "KNOWLEDGE");
                nonBlank(value, "description");
                integer(value, "timeoutSeconds", 10, 1, 120);
                integer(value, "retries", 0, 0, 3);
                if (value.has("requiresApproval")) {
                    require(value.get("requiresApproval").isBoolean(), "INVALID_REQUIRES_APPROVAL");
                }
                switch (value.get("kind").asText()) {
                    case "JAVA" -> nonBlank(value, "handler");
                    case "TOOL", "KNOWLEDGE" -> nonBlank(value, "target");
                    case "MARKDOWN" -> {
                        if (value.has("resource")) {
                            nonBlank(value, "resource");
                        } else {
                            nonBlank(value, "document");
                        }
                    }
                    default -> nonBlank(value, "document");
                }
            }
            case "TOOL" -> {
                oneOf(value, "kind", "MCP", "API", "SCRIPT");
                nonBlank(value, "connection");
                nonBlank(value, "path");
                require(value.path("path").asText().startsWith("/") && !value.path("path").asText().startsWith("//"),
                    "RELATIVE_TOOL_PATH");
                if (value.path("kind").asText().equals("API")) {
                    if (value.has("method")) {
                        oneOf(value, "method", "GET", "POST");
                    }
                } else {
                    nonBlank(value, "operation");
                }
            }
            case "KNOWLEDGE" -> {
                oneOf(value, "provider", "LOCAL", "BAILIAN", "DIANJIN", "CUSTOM");
                if (value.has("policyRef")) {
                    validatePolicy(value);
                }
                if ("LOCAL".equals(value.get("provider").asText())) {
                    array(value, "documents", true);
                } else {
                    nonBlank(value, "connection");
                }
            }
            default -> throw new IllegalArgumentException(type);
        }
    }

    private static void validatePolicy(JsonNode value) {
        oneOf(value, "provider", "LOCAL");
        nonBlank(value, "policyRef");
        require(value.get("policyRef").textValue().length() <= 80, "INVALID_POLICY_REF");
        strings(value, "requiredScopes");
        LocalDate start = policyDate(value, "effectiveFrom");
        if (value.has("effectiveUntil")) {
            require(!policyDate(value, "effectiveUntil").isBefore(start), "INVALID_POLICY_PERIOD");
        }
        array(value, "documents", true);
        require(!value.path("documents").isEmpty(), "EMPTY_POLICY");
        var sources = new HashSet<String>();
        for (var doc : value.path("documents")) {
            nonBlank(doc, "source");
            nonBlank(doc, "title");
            nonBlank(doc, "text");
            strings(doc, "tags");
            require(doc.get("source").textValue().length() <= 120 && doc.get("title").textValue().length() <= 120
                && doc.get("text").textValue().length() <= 1800, "POLICY_CLAUSE_TOO_LONG");
            require(sources.add(doc.get("source").textValue()), "DUPLICATE_POLICY_CLAUSE");
        }
    }

    private static LocalDate policyDate(JsonNode value, String field) {
        String text = value.path(field).asText("");
        require(text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"), "INVALID_POLICY_PERIOD");
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
            throw new ResponseStatusException(BAD_REQUEST, "INVALID_POLICY_PERIOD", ex);
        }
    }

    /** 发布与路由共用树结构校验，根节点为第一层，只有绑定技能的节点才计入候选规则。 */
    public static void validateIntentTree(JsonNode tree) {
        array(tree, "nodes", true);
        walkNodes(tree.get("nodes"), new HashSet<>(), 1, 0);
    }

    private static int walkNodes(JsonNode nodes, Set<String> ids, int depth, int rules) {
        require(depth <= MAX_INTENT_DEPTH && nodes.size() <= MAX_INTENT_SIBLINGS, "INTENT_TREE_LIMIT");
        for (var n : nodes) {
            nonBlank(n, "id");
            require(INTENT_ID.matcher(n.get("id").textValue()).matches(), "INVALID_INTENT_ID");
            require(ids.add(n.get("id").asText()), "DUPLICATE_INTENT");
            strings(n, "terms");
            strings(n, "skills");
            if (n.path("skills").size() > 0) {
                rules++;
                require(rules <= MAX_INTENT_RULES, "INTENT_TREE_LIMIT");
            }
            if (n.has("children")) {
                array(n, "children", true);
                if (!n.get("children").isEmpty()) {
                    rules = walkNodes(n.get("children"), ids, depth + 1, rules);
                }
            }
        }
        return rules;
    }

    private static void rejectSecrets(JsonNode node, int depth) {
        require(depth <= 24, "CONFIG_DEPTH");
        if (node.isObject()) {
            node.properties().forEach(e -> {
                String name = e.getKey().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                require(
                    !Set.of("password", "secret", "apikey", "authorization", "accesstoken", "bearertoken", "privatekey")
                        .contains(name), "USE_DEPLOYMENT_SECRET_REFERENCE");
                rejectSecrets(e.getValue(), depth + 1);
            });
        }
        if (node.isArray()) {
            node.forEach(n -> rejectSecrets(n, depth + 1));
        }
    }

    static void require(boolean condition, String code) {
        if (!condition) {
            throw new ResponseStatusException(BAD_REQUEST, code);
        }
    }

    private static void array(JsonNode n, String field, boolean required) {
        if (required || n.has(field)) {
            require(n.path(field).isArray() && n.path(field).size() <= 512, "INVALID_" + field);
        }
    }

    private static void strings(JsonNode n, String field) {
        array(n, field, false);
        for (var s : n.path(field)) {
            require(s.isTextual() && !s.textValue().isBlank(), "INVALID_" + field);
        }
    }

    private static void nonBlank(JsonNode n, String field) {
        require(n.path(field).isTextual() && !n.get(field).textValue().isBlank(), "REQUIRED_" + field);
    }

    private static void oneOf(JsonNode n, String field, String... choices) {
        require(Arrays.asList(choices).contains(n.path(field).asText()), "INVALID_" + field);
    }

    private static void temperature(JsonNode value, String field) {
        if (value.has(field)) {
            JsonNode temperature = value.get(field);
            require(temperature.isNumber() && temperature.asDouble() >= 0 && temperature.asDouble() <= 2,
                "TEMPERATURE");
        }
    }

    private static int integer(JsonNode n, String field, int fallback, int low, int high) {
        if (n.has(field)) {
            require(n.get(field).isIntegralNumber() && n.get(field).canConvertToInt(), "INVALID_" + field);
        }
        int value = n.path(field).asInt(fallback);
        require(value >= low && value <= high, "INVALID_" + field);
        return value;
    }
}
