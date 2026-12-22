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
     *
     * @param id 本次请求内唯一的控件标识，用于生成模型可调用的工具名
     * @param kind 控件类型，例如 {@code line} 表示折线图，{@code select} 表示选择框
     * @param label 控件的默认标题，模型未提供标题时使用
     * @param choices 允许模型选择的候选值，最多 30 项，选择框必须至少提供一项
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
     *
     * @param threadId 要继续对话的会话编号，未传时由服务端创建新会话
     * @param runId 本次任务的幂等标识，未传时由服务端生成，重试同一请求时应沿用原编号
     * @param question 用户本轮提出的问题，不能为空白，最长 3000 个字符
     * @param workflow 要执行的工作流标识，未指定时由单个智能体回答
     * @param agent 单智能体模式下使用的智能体标识，未指定时根据研究对象和问题选择
     * @param documents 允许从中检索相关片段的文档编号，最多 4 个
     * @param controls 前端声明的可更新控件，最多 12 个，控件标识不能重复
     * @param intentOverride 本轮用于替换默认意图识别规则的意图树
     * @param snapshotId 供本轮分析工具读取的持仓快照编号
     * @param focus 新建研究会话时指定的两份报告和证券，后续追问沿用会话中的研究对象
     * @param continueFrom 用户主动续写的上一轮编号，内容由服务端按会话权限读取
     */
    public record Request(UUID threadId, UUID runId, String question, String workflow, String agent, List<UUID> documents,
                   List<Widget> controls, JsonNode intentOverride, UUID snapshotId,
                   @JsonInclude(JsonInclude.Include.NON_NULL) Focus focus,
                   @JsonInclude(JsonInclude.Include.NON_NULL) UUID continueFrom) {

        public Request(UUID threadId, UUID runId, String question, String workflow, String agent, List<UUID> documents,
            List<Widget> controls, JsonNode intentOverride, UUID snapshotId, Focus focus) {
            this(threadId, runId, question, workflow, agent, documents, controls, intentOverride, snapshotId, focus, null);
        }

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
            if (continueFrom != null && (threadId == null || workflow != null || !"assistant".equals(agent)
                || snapshotId != null || !documents.isEmpty() || !controls.isEmpty()
                || (intentOverride != null && !intentOverride.isNull()))) {
                throw Problem.bad("INVALID_CONTINUATION");
            }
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
