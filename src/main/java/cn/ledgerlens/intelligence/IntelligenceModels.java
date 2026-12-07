package cn.ledgerlens.intelligence;

import cn.ledgerlens.runtime.DeepSeekModels;
import cn.ledgerlens.runtime.ModelCallLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;

/**
 * 按智能体配置选择会话模型，并提供意图分类等辅助调用。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class IntelligenceModels {
    private final Model standard;
    private final Environment env;
    private final ModelCallLimiter modelCalls;

    IntelligenceModels(Model standard, Environment env) {
        this(standard, env, new ModelCallLimiter(ModelCallLimiter.DEFAULT_LIMIT));
    }

    @Autowired
    IntelligenceModels(Model standard, Environment env, ModelCallLimiter modelCalls) {
        this.standard = standard;
        this.env = env;
        this.modelCalls = modelCalls;
    }

    ModelCallLimiter callLimiter() {
        return modelCalls;
    }

    boolean offline() {
        return env.matchesProfiles("demo & !deepseek");
    }

    Model choose(JsonNode config, List<String> selected) {
        if (offline())
            return new RoutingFixture(selected);
        if (config.isMissingNode() || config.isEmpty())
            return standard;
        var generation =
            GenerateOptions.builder().maxTokens(Math.max(64, Math.min(4096, config.path("maxTokens").asInt(600))))
                .temperature(Math.max(0, Math.min(2, config.path("temperature").asDouble(0.2))))
                .executionConfig(ExecutionConfig.builder().timeout(Duration.ofSeconds(20)).maxAttempts(1).build())
                .build();
        if (DeepSeekModels.enabled(env))
            return DeepSeekModels.create(env, config.path("modelName").asText(null), generation, true);
        return OpenAIChatModel.builder().baseUrl(env.getRequiredProperty("ledger.model-origin"))
            .endpointPath(env.getRequiredProperty("ledger.model-path"))
            .apiKey(env.getRequiredProperty("ledger.model-key"))
            .modelName(config.path("modelName").asText(env.getRequiredProperty("ledger.model-name")))
            .generateOptions(generation).stream(true).build();
    }

    public String ask(String instruction, String question) {
        if (offline())
            return "";
        try {
            var parts = modelCalls.guard(() -> standard.stream(
                    List.of(new SystemMessage(instruction), new UserMessage(question)), List.of(),
                    GenerateOptions.builder().maxTokens(420).build())).flatMapIterable(ChatResponse::getContent)
                .ofType(TextBlock.class).map(TextBlock::getText).collectList().block(Duration.ofSeconds(7));
            return parts == null ? "" : Data.cut(String.join("", parts), 8000);
        } catch (RuntimeException e) {
            return "";
        } // 外部模型不可用时，回到有界规则摘要或规则分类。
    }

    /**
     * 离线演示用的路由模型，根据会话内容生成工具调用以展示助手流程。
     */
    static final class RoutingFixture implements Model {
        private final List<String> selected;

        RoutingFixture(List<String> selected) {
            this.selected = List.copyOf(selected);
        }

        public String getModelName() {
            return "ledger-intent-fixture";
        }

        public Flux<ChatResponse> stream(List<Msg> msgs, List<ToolSchema> tools, GenerateOptions opt) {
            var names = tools.stream().map(ToolSchema::getName).toList();
            var chosen = selected.stream().filter(names::contains).toList();
            String question =
                msgs.stream().filter(UserMessage.class::isInstance).map(Msg::getTextContent).reduce((a, b) -> b)
                    .orElse("");
            var financial = new ArrayList<String>();
            if (names.contains("snapshot_overview") && question.matches("(?s).*(概览|市值|规模|数量).*"))
                financial.add("snapshot_overview");
            if (names.contains("snapshot_limits") && question.matches("(?s).*(集中度|限额|越限|超限|权重).*"))
                financial.add("snapshot_limits");
            if (!financial.isEmpty())
                chosen = financial;
            var widget = names.stream().filter(n -> n.startsWith("widget_")).findFirst();
            if (widget.isPresent() && question.matches("(?s).*(展示|图表|选择|绘制|控件).*")) {
                var chosenWithWidget = new ArrayList<>(financial);
                chosenWithWidget.add(widget.get());
                chosen = chosenWithWidget;
            }
            if (names.contains("run_workflow") && question.contains("调用子流程"))
                chosen = List.of("run_workflow");
            if (names.contains("plan_todo_steps") && (question.contains("任务清单") || question.contains("待办清单")))
                chosen = List.of("plan_todo_steps");
            if (names.contains("flow_decision"))
                chosen = List.of("flow_decision");
            if (chosen.isEmpty() && !names.isEmpty())
                chosen = List.of(names.get(0));
            List<ContentBlock> content = new ArrayList<>();
            if (msgs.stream().anyMatch(ToolResultMessage.class::isInstance) || chosen.isEmpty())
                content.add(TextBlock.builder().text("本轮处理完成。").build());
            else
                for (var n : chosen) {
                    var schema = tools.stream().filter(t -> t.getName().equals(n)).findFirst().orElseThrow();
                    Map<String, Object> input = new LinkedHashMap<>();
                    var properties = Data.JSON.valueToTree(schema.getParameters()).path("properties");
                    if (n.equals("plan_todo_steps"))
                        input.put("titles", List.of("核对估值来源", "复算头寸集中度", "整理制度证据"));
                    else if (n.equals("run_workflow"))
                        input.put("task", question);
                    else if (n.equals("flow_decision")) {
                        var choices = properties.path("next").path("enum");
                        boolean mayFinish = !properties.path("done").has("enum");
                        boolean priorWork = question.contains("前序结果：{") && !question.endsWith("前序结果：{}");
                        boolean done = choices.isEmpty() || mayFinish && priorWork;
                        input.put("text", "已按教学流程核对本阶段。");
                        input.put("done", done);
                        if (!done)
                            input.put("next", choices.get(0).asText());
                    } else if (n.equals("sensitive_transfer")) {
                        input.put("amount", 100);
                        input.put("currency", "CNY");
                        input.put("counterparty", "教学账户");
                    } else if (n.startsWith("widget_")) {
                        properties.fields().forEachRemaining(e -> {
                            var prop = e.getValue();
                            var options = prop.path("enum");
                            Object sample = options.isArray() && !options.isEmpty() ? options.get(0).asText()
                                : switch (prop.path("type").asText()) {
                                    case "boolean" -> true;
                                    case "number", "integer" -> 1;
                                    case "object" -> Map.of();
                                    case "array" -> List.of(Map.of("label", "演示 A", "value", 30),
                                        Map.of("label", "演示 B", "value", 70));
                                    default -> "控件演示数据";
                                };
                            input.put(e.getKey(), sample);
                        });
                    }
                    content.add(ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(n).input(input)
                        .content(Data.json(input)).build());
                }
            return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(content).build());
        }
    }
}
