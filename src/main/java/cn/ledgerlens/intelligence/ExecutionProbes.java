package cn.ledgerlens.intelligence;

import cn.ledgerlens.intelligence.connector.ApiSchema;
import cn.ledgerlens.intelligence.context.KnowledgeSearch;
import cn.ledgerlens.intelligence.intent.IntentPipeline;
import cn.ledgerlens.intelligence.skill.SkillCatalog;
import cn.ledgerlens.ops.AssetProbe;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 上线前的镜像试跑不写用户记忆。外部连接器的接口预览只解析契约，不发起业务调用。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Configuration
class ExecutionProbes {
    private static AssetProbe probe(String type, BiFunction<JsonNode, JsonNode, Object> task) {
        return new AssetProbe() {
            public String type() {
                return type;
            }

            public JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input) {
                return Data.JSON.valueToTree(task.apply(draft, input));
            }
        };
    }

    @Bean
    AssetProbe skillExecutionProbe(SkillCatalog skills) {
        return probe("SKILL",
            (draft, input) -> Map.of("mode", "contract", "kind", draft.path("kind").asText(), "description",
                draft.path("description").asText(), "document", draft.path("document").asText(""), "inputSchema",
                draft.path("inputSchema")));
    }

    @Bean
    AssetProbe knowledgeExecutionProbe(KnowledgeSearch search) {
        return new AssetProbe() {
            public String type() {
                return "KNOWLEDGE";
            }

            public JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input) {
                if (!"LOCAL".equals(draft.path("provider").asText())) {
                    return Data.JSON.valueToTree(
                        Map.of("mode", "connection-contract", "provider", draft.path("provider").asText(), "connection",
                            draft.path("connection").asText()));
                }
                String q = input.path("question").asText(input.path("text").asText(""));
                if (q.isBlank()) {
                    throw Data.bad("PREVIEW_QUESTION_REQUIRED");
                }
                var scope = Set.copyOf(Data.strings(draft.path("requiredScopes")));
                var caller = new IntelligenceService.Caller(tenant, subject, scope, "preview");
                return Data.JSON.valueToTree(Map.of("mode", "local-retrieval", "hits",
                    search.search(Map.of(key, draft), List.of(key), caller, q, Data.strings(input.path("tags")))));
            }
        };
    }

    @Bean
    AssetProbe toolExecutionProbe() {
        return probe("TOOL", (draft, input) -> {
            var resolved = ApiSchema.resolve(draft);
            return Map.of("mode", "connection-contract", "operation", resolved.path("operation").asText(), "method",
                resolved.path("method").asText("POST"), "path", resolved.path("path").asText(), "connection",
                resolved.path("connection").asText(), "inputSchema", resolved.path("inputSchema"));
        });
    }

    @Bean
    AssetProbe modelExecutionProbe() {
        return probe("MODEL",
            (draft, input) -> Map.of("mode", "model-config", "modelName", draft.path("modelName").asText(),
                "effectiveMaxTokens", Math.max(64, Math.min(4096, draft.path("maxTokens").asInt(600))), "temperature",
                Math.max(0, Math.min(2, draft.path("temperature").asDouble(0.2)))));
    }

    @Bean
    AssetProbe agentExecutionProbe(SkillCatalog catalog) {
        return new AssetProbe() {
            public String type() {
                return "AGENT";
            }

            public JsonNode preview(String tenant, String user, String key, JsonNode draft, JsonNode input) {
                Set<String> scopes = Set.copyOf(Data.strings(input.path("scopes")));
                if (!scopes.containsAll(Data.strings(draft.path("requiredScopes")))) {
                    return Data.JSON.valueToTree(Map.of("mode", "permission-check", "permitted", false));
                }
                var actor = new IntelligenceService.Caller(tenant, user, scopes, "preview");
                var route = new IntentPipeline.Route("", Map.of(), "preview", "PLANNER", List.of());
                var visible = catalog.bind(actor, UUID.randomUUID(), draft, route, e -> {
                }, null, null, null);
                return Data.JSON.valueToTree(Map.of("mode", "tool-registration", "permitted", true, "visibleTools",
                    visible.stream().map(t -> t.getName()).toList()));
            }
        };
    }
}

