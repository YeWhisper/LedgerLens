package cn.ledgerlens.intelligence.skill;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.JavaSkill;
import cn.ledgerlens.intelligence.approval.HITLStore;
import cn.ledgerlens.intelligence.connector.ApiSchema;
import cn.ledgerlens.intelligence.connector.EnterpriseTools;
import cn.ledgerlens.intelligence.context.KnowledgeSearch;
import cn.ledgerlens.intelligence.context.PolicyResearch.Analysis;
import cn.ledgerlens.intelligence.context.PolicyResearch.Investigation;
import cn.ledgerlens.intelligence.intent.IntentPipeline;
import cn.ledgerlens.ops.asset.AssetRegistry;
import cn.ledgerlens.research.execution.AgentEngine.PortfolioSkills;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import static cn.ledgerlens.intelligence.IntelligenceService.*;

/**
 * 根据当前身份和已发布的配置，把 Java 技能、知识检索及外部工具装配为 AgentScope 工具。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class SkillCatalog {
    private final AssetRegistry registry;
    private final KnowledgeSearch knowledge;
    private final EnterpriseTools enterprise;
    private final Map<String, JavaSkill> beans;
    private final Map<String, JsonNode> bundledSkills = Data.fields(Data.yaml("skills.yml"));
    private final Map<String, JsonNode> bundledKnowledge = Data.fields(Data.yaml("knowledge.yml"));
    private final HITLStore hitl;

    public SkillCatalog(AssetRegistry registry, KnowledgeSearch knowledge, EnterpriseTools enterprise,
        List<JavaSkill> handlers, HITLStore hitl) {
        this.registry = registry;
        this.knowledge = knowledge;
        this.enterprise = enterprise;
        this.hitl = hitl;
        Map<String, JavaSkill> names = new HashMap<>();
        for (var h : handlers) {
            if (names.put(h.name(), h) != null) {
                throw new IllegalArgumentException("Duplicate JavaSkill: " + h.name());
            }
        }
        beans = Map.copyOf(names);
    }

    /** 专项任务只执行固定的 Java 归因和可选行情读取，不加载可配置工具或模型参数。 */
    public Analysis analyze(Caller actor, UUID run, Investigation evidence) {
        if (!actor.scopes().contains("research")) {
            throw Data.denied();
        }
        var selection = evidence.selection();
        var risk = PortfolioSkills.attribute(selection);
        var previous = evidence.previous();
        var current = evidence.current();
        String policy;
        if (previous.clauses().isEmpty() || current.clauses().isEmpty()) {
            policy = "制度依据不足，无法核定两期条款变化。";
        } else if (previous.asset().equals(current.asset()) && previous.version() == current.version()) {
            policy = "两期命中同一制度版本。";
        } else {
            // 两次检索都只取前三条。未命中不能解释为条款新增或废止。
            long changed = previous.clauses().stream().filter(before -> current.clauses().stream()
                .anyMatch(after -> before.source().equals(after.source()) && !before.text().equals(after.text())))
                .count();
            policy = "两期命中的制度版本不同，" + (changed > 0 ? "有 " + changed + " 条同号原文不同。"
                : "未检出同号条款的正文变化。") + "需核对适用范围和限额条款。";
        }
        if (!selection.previous().policyRef().equals(selection.current().policyRef())) {
            policy = "快照引用的制度编号发生变化。" + policy;
        }
        var quote = enterprise.quote(actor, run, selection.change().instrument(), selection.current().currency());
        return new Analysis(risk, policy, quote);
    }

    public List<AgentTool> bind(Caller actor, UUID turn, JsonNode agent, IntentPipeline.Route route,
        Consumer<Evidence> committed, Attempt attempt, UUID thread, Runnable onPause) {
        var skills = new LinkedHashMap<>(bundledSkills);
        skills.putAll(registry.active(actor.tenant(), "SKILL", actor.user()));
        var tools = new LinkedHashMap<String, JsonNode>();
        registry.active(actor.tenant(), "TOOL", actor.user()).forEach((name, raw) -> {
            if (!raw.path("enabled").asBoolean(true)) {
                return;
            }
            var tool = ApiSchema.resolve(raw);
            tools.put(name, tool);
            // 发布的工具在下一轮即可成为 Agent 的候选；已有同名业务技能的授权定义始终优先。
            var implicit = Data.JSON.createObjectNode().put("kind", "TOOL").put("target", name)
                .put("description", tool.path("description").asText(name));
            implicit.set("requiredScopes", tool.path("requiredScopes"));
            skills.putIfAbsent(name, implicit);
        });
        var sources = new LinkedHashMap<>(bundledKnowledge);
        sources.putAll(registry.active(actor.tenant(), "KNOWLEDGE", actor.user()));
        registry.disabled(actor.tenant(), "SKILL").forEach(skills::remove);
        registry.disabled(actor.tenant(), "KNOWLEDGE").forEach(sources::remove);
        String mode = agent.path("permission").asText("FILTER");
        List<String> allowed = Data.strings(agent.path("skills"));
        List<AgentTool> result = new ArrayList<>();
        for (var item : skills.entrySet()) {
            String name = item.getKey();
            JsonNode def = item.getValue();
            if (!def.path("enabled").asBoolean(true) || agent.has("skills") && !allowed.contains(name)) {
                continue;
            }
            if (!route.skills().isEmpty() && !route.skills().contains(name)) {
                continue;
            }
            var scopes = new HashSet<>(Data.strings(def.path("requiredScopes")));
            if (def.hasNonNull("scope")) {
                scopes.add(def.get("scope").asText());
            }
            if (!"NONE".equals(mode) && !actor.scopes().containsAll(scopes)) {
                if ("REJECT".equals(mode)) {
                    throw Data.denied();
                }
                continue;
            }
            String target = def.path("target").asText("");
            JsonNode external = tools.get(target);
            JsonNode schema = def.path("inputSchema");
            if (schema.isMissingNode() && external != null) {
                schema = external.path("inputSchema");
            }
            Map<String, Object> parameters = schema.isObject() ? Data.JSON.convertValue(schema, new TypeReference<>() {
            }) : Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
            String description = def.path("description").asText(name);
            String doc = def.path("document").asText("");
            if ("MARKDOWN".equals(def.path("kind").asText()) && def.hasNonNull("resource")) {
                doc = Data.document(def.path("resource").asText());
            }
            String contract = doc;
            int timeout = Math.max(1, Math.min(120, def.path("timeoutSeconds").asInt(12)));
            int retries = Math.max(0, Math.min(3, def.path("retries").asInt(0)));
            result.add(new AgentTool() {
                public String getName() {
                    return name;
                }

                public String getDescription() {
                    return Data.cut(contract.isBlank() ? description : description + "\n" + contract, 3500);
                }

                public Map<String, Object> getParameters() {
                    return parameters;
                }

                public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                    Map<String, Object> args = param.getInput() == null ? Map.of() : param.getInput();
                    boolean guarded = def.path("requiresApproval").asBoolean() || (external != null && external.path(
                        "requiresApproval").asBoolean());
                    String key = Data.operationKey(turn, name, def, external, args);
                    var gate = guarded ? hitl.check(actor, attempt, thread, name, key, args) : null;
                    if (gate != null && !"GRANTED".equals(gate.status())) {
                        if ("PENDING".equals(gate.status())) {
                            onPause.run();
                        }
                        List<Evidence> saved =
                            gate.receipt() != null ? List.of(Data.JSON.convertValue(gate.receipt(), Evidence[].class))
                                : List.of(new Evidence(name, "审批状态 " + gate.status(), "approval:" + gate.id()));
                        saved.forEach(committed);
                        return Mono.just(ToolResultBlock.text(Data.json(saved)));
                    }
                    var call = Mono.fromCallable(() -> {
                        List<Evidence> evidence = switch (def.path("kind").asText()) {
                            case "YAML", "MARKDOWN" -> {
                                var gathered = new ArrayList<Evidence>();
                                if (!contract.isBlank()) {
                                    gathered.add(new Evidence(name, contract, "skill:" + name));
                                }
                                if (!target.isBlank()) {
                                    gathered.add(invokeExternal(actor, name, external, args, key, timeout));
                                }
                                yield gathered;
                            }
                            case "JAVA" -> {
                                var handler = beans.get(def.path("handler").asText());
                                if (handler == null) {
                                    throw Data.unavailable("JAVA_HANDLER_MISSING");
                                }
                                yield List.of(new Evidence(name,
                                    handler.execute(actor, route.rewritten(), route.entities(), args),
                                    "java:" + handler.name()));
                            }
                            case "KNOWLEDGE" -> {
                                var refs = Data.strings(def.path("sources"));
                                var hits = knowledge.search(sources, refs.isEmpty() ? List.of(target) : refs, actor,
                                    route.rewritten(), Data.strings(def.path("tags")));
                                yield hits.stream().map(h -> new Evidence(name, h.text(), h.source())).toList();
                            }
                            case "TOOL" -> List.of(invokeExternal(actor, name, external, args, key, timeout));
                            default -> throw Data.bad("UNKNOWN_SKILL_KIND");
                        };
                        return List.copyOf(evidence);
                    }).subscribeOn(Schedulers.boundedElastic()).timeout(Duration.ofSeconds(timeout));
                    if (retries > 0 && !guarded) {
                        call = call.retryWhen(Retry.backoff(retries, Duration.ofMillis(150)).filter(
                            ex -> !(ex instanceof ResponseStatusException r) || r.getStatusCode().is5xxServerError()));
                    }
                    // 只在成功尝试后提交证据。上游收到的幂等键在每次重试时保持一致。
                    return call.map(items -> {
                        if (gate != null) {
                            hitl.completed(gate.id(), items);
                        }
                        items.forEach(committed);
                        return ToolResultBlock.text(items.isEmpty() ? "当前知识源没有匹配依据。" : Data.json(items));
                    });
                }
            });
        }
        return result;
    }

    private Evidence invokeExternal(Caller actor, String name, JsonNode def, Map<String, Object> args, String key,
        int timeout) {
        if (def == null || !def.path("enabled").asBoolean(true)) {
            throw Data.unavailable("TOOL_ASSET_MISSING");
        }
        if (!actor.scopes().containsAll(Data.strings(def.path("requiredScopes")))) {
            throw Data.denied();
        }
        return new Evidence(name, enterprise.execute(def, actor, args, key, timeout),
            def.path("connection").asText() + ":" + def.path("operation").asText(name));
    }
}
