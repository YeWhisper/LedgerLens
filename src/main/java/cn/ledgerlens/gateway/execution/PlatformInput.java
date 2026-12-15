package cn.ledgerlens.gateway.execution;

import cn.ledgerlens.research.HoldingChanges.Focus;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 解析网关接受的消息格式，并校验运行参数和前端声明的交互控件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class PlatformInput {
    public static String lastUserMessage(JsonNode messages) {
        if (messages == null || !messages.isArray() || messages.isEmpty() || messages.size() > 100) {
            throw Problem.bad("INVALID_MESSAGES");
        }
        JsonNode last = messages.get(messages.size() - 1);
        if (!"user".equals(last.path("role").asText())) {
            throw Problem.bad("EXPECTED_USER_MESSAGE");
        }
        JsonNode content = last.path("content");
        if (content.isTextual()) {
            return content.textValue();
        }
        var text = new StringBuilder();
        if (content.isArray()) {
            for (var c : content) {
                if ("text".equals(c.path("type").asText())) {
                    text.append(c.path("text").asText()).append('\n');
                }
            }
        }
        return text.toString().strip();
    }

    /**
     * 由前端声明的控件契约，限定模型可填写的控件类型和候选值。
     */
    record Widget(String id, String kind, String label, List<String> choices) {
        Widget {
            if (id == null || !id.matches("[a-z][a-z0-9_]{0,31}") || label == null || label.length() > 80 || !Set.of(
                    "line", "bar", "pie", "metric", "table", "volume", "select", "confirm")
                .contains(kind == null ? "" : kind)) {
                throw Problem.bad("INVALID_WIDGET");
            }
            choices = choices == null ? List.of() : List.copyOf(choices);
            if (choices.size() > 30 || choices.stream().anyMatch(c -> c == null || c.length() > 80) || (kind.equals(
                "select") && choices.isEmpty())) {
                throw Problem.bad("INVALID_WIDGET_OPTIONS");
            }
        }
    }

    /**
     * 归一化后的助手请求，包含会话、问题和本次允许使用的文档与工作流。
     */
    public record Request(UUID threadId, UUID runId, String question, String workflow, String agent, List<UUID> documents,
                   List<Widget> controls, JsonNode intentOverride, UUID snapshotId,
                   @JsonInclude(JsonInclude.Include.NON_NULL) Focus focus) {
        public Request(UUID threadId, UUID runId, String question, String workflow, String agent, List<UUID> documents,
            List<Widget> controls, JsonNode intentOverride, UUID snapshotId) {
            this(threadId, runId, question, workflow, agent, documents, controls, intentOverride, snapshotId, null);
        }

        public Request {
            if (question == null || question.isBlank() || question.length() > 3000) {
                throw Problem.bad("INVALID_QUESTION");
            }
            if (agent != null && !validKey(agent) || workflow != null && !validKey(workflow)) {
                throw Problem.bad("INVALID_ASSET_KEY");
            }
            if (focus != null && threadId != null) {
                throw Problem.bad("NEW_RESEARCH_THREAD_REQUIRED");
            }
            if (agent == null && focus != null) {
                agent = "assistant";
            }
            if (agent == null) {
                agent = question.contains("任务清单") || question.contains("待办清单") ? "todo" : "assistant";
            }
            documents = documents == null ? List.of() : List.copyOf(documents);
            controls = controls == null ? List.of() : List.copyOf(controls);
            if (documents.size() > 4 || controls.size() > 12 || controls.stream().map(Widget::id).distinct()
                .count() != controls.size()) {
                throw Problem.bad("TOO_MANY_OR_DUPLICATE_BINDINGS");
            }
        }

        private static boolean validKey(String s) {
            return s.matches("[A-Za-z][a-zA-Z0-9._-]{0,79}");
        }
    }
}
