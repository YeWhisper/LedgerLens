package cn.ledgerlens.gateway.a2a;

import cn.ledgerlens.gateway.execution.PlatformStore;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * A2A 0.3 JSON-RPC 与 AG-UI 之间只转换业务事件，数据库的任务和权限仍由网关管理。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class A2aWire {
    static final String EXT = "urn:ledgerlens:ag-ui";

    private A2aWire() {
    }

    static Map<String, Object> rpc(Object id, Object value) {
        return Map.of("jsonrpc", "2.0", "id", id, "result", value);
    }

    public static Map<String, Object> error(Object id, int code, String message) {
        var body = new LinkedHashMap<String, Object>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("error", Map.of("code", code, "message", message));
        return body;
    }

    static UUID runId(Identity who, String messageId) {
        if (messageId.isBlank() || messageId.length() > 160) {
            throw Problem.bad("INVALID_MESSAGE_ID");
        }
        // 两个机构可以发送相同的 messageId，重放只在当前租户和用户内幂等。
        return UUID.nameUUIDFromBytes(
            String.join("\0", who.tenant(), who.user(), messageId).getBytes(StandardCharsets.UTF_8));
    }

    static String text(JsonNode msg) {
        var parts = msg.path("parts");
        if (!"user".equals(msg.path("role").asText()) || !parts.isArray() || parts.isEmpty()) {
            throw Problem.bad("EXPECTED_USER_TEXT");
        }
        var text = new StringJoiner("\n");
        for (var part : parts) {
            if (!"text".equals(part.path("kind").asText()) || !part.path("text").isTextual()) {
                throw Problem.bad("UNSUPPORTED_PART");
            }
            text.add(part.get("text").textValue());
        }
        return text.toString();
    }

    static Map<String, Object> task(PlatformStore.State s) {
        String state = switch (s.status()) {
            case "QUEUED" -> "submitted";
            case "RUNNING" -> "working";
            case "PAUSED" -> "input-required";
            case "DONE" -> "completed";
            default -> "failed";
        };
        var result = new LinkedHashMap<String, Object>();
        result.put("kind", "task");
        result.put("id", s.runId());
        result.put("contextId", s.threadId());
        result.put("status", Map.of("state", state));
        if (s.text() != null && !s.text().isBlank()) {
            result.put("artifacts", List.of(Map.of("artifactId", s.runId().toString(), "parts",
                List.of(Map.of("kind", "text", "text", s.text())))));
        }
        return result;
    }

    static Map<String, Object> update(UUID run, UUID thread, JsonNode event) {
        var result = new LinkedHashMap<String, Object>();
        result.put("taskId", run);
        result.put("contextId", thread);
        result.put("metadata", Map.of(EXT, event));
        String type = event.path("type").asText();
        if (type.equals("TEXT_MESSAGE_CONTENT") || type.equals("TEXT_MESSAGE_END")) {
            boolean end = type.equals("TEXT_MESSAGE_END");
            result.put("kind", "artifact-update");
            result.put("artifact", Map.of("artifactId", event.path("messageId").asText(run.toString()), "parts",
                List.of(Map.of("kind", "text", "text", end ? "" : event.path("delta").asText()))));
            result.put("append", true);
            result.put("lastChunk", end);
        } else if (type.equals("TEXT_MESSAGE_START")) {
            result.put("kind", "artifact-update");
            result.put("artifact", Map.of("artifactId", event.path("messageId").asText(run.toString()), "parts",
                List.of(Map.of("kind", "text", "text", ""))));
            result.put("append", false);
            result.put("lastChunk", false);
        } else {
            String state = switch (type) {
                case "RUN_FINISHED" -> "completed";
                case "RUN_ERROR" -> "failed";
                case "STATE_DELTA" ->
                    "PAUSED".equals(event.at("/delta/0/value").asText()) ? "input-required" : "working";
                default -> "working";
            };
            result.put("kind", "status-update");
            result.put("status", Map.of("state", state));
            result.put("final", !state.equals("working"));
        }
        return result;
    }

    /** 消费第三方原生 A2A 流时维护消息边界。对端不能直接下发本工作台的动作或控件指令。 */
    static final class Reader {
        private final Set<String> open = new LinkedHashSet<>();
        private final Map<String, StringBuilder> messages = new LinkedHashMap<>();
        private int characters;
        private String runId, threadId;
        private boolean started, finished;

        List<Map<String, Object>> accept(JsonNode item) {
            if (finished) {
                return List.of();
            }
            if (item.has("error")) {
                finished = true;
                return List.of(Map.of("type", "RUN_ERROR", "message", "对端返回协议错误"));
            }
            var r = item.path("result");
            String kind = r.path("kind").asText();
            if (!Set.of("task", "message", "artifact-update", "status-update").contains(kind)) {
                throw Problem.bad("INVALID_A2A_EVENT");
            }
            var out = new ArrayList<Map<String, Object>>();
            if (!started) {
                runId = r.path("taskId").asText(r.path("id").asText(r.path("messageId").asText()));
                threadId = r.path("contextId").asText(runId);
                out.add(Map.of("type", "RUN_STARTED", "runId", runId, "threadId", threadId));
                started = true;
            }
            var original = r.path("metadata").path(EXT);
            String originalType = original.path("type").asText();
            var allowedFields = switch (originalType) {
                case "TOOL_CALL_START" -> List.of("toolCallId", "toolCallName");
                case "TOOL_CALL_ARGS" -> List.of("toolCallId", "delta");
                case "TOOL_CALL_END" -> List.of("toolCallId");
                case "TOOL_CALL_RESULT" -> List.of("toolCallId", "messageId", "role", "content");
                case "STEP_STARTED", "STEP_FINISHED" -> List.of("stepName");
                default -> List.<String>of();
            };
            if (!allowedFields.isEmpty()) {
                var ev = new LinkedHashMap<String, Object>();
                ev.put("type", originalType);
                for (var name : allowedFields) {
                    if (original.path(name).isTextual()) {
                        ev.put(name, original.get(name).textValue());
                    }
                }
                out.add(ev);
            }
            if (kind.equals("artifact-update")) {
                parts(out, r.path("artifact").path("artifactId").asText(), r.path("artifact").path("parts"),
                    r.path("lastChunk").asBoolean(), r.path("append").asBoolean(false));
            }
            if (kind.equals("task")) {
                for (var a : r.path("artifacts")) {
                    parts(out, a.path("artifactId").asText(), a.path("parts"), true, false);
                }
            }
            if (kind.equals("message")) {
                parts(out, r.path("messageId").asText(), r.path("parts"), true, false);
            }
            var statusMessage = r.at("/status/message");
            if (statusMessage.isObject()) {
                parts(out, statusMessage.path("messageId").asText(runId + "-status"), statusMessage.path("parts"), true,
                    false);
            }
            String state = r.at("/status/state").asText();
            if (!state.isBlank() && !state.equals("working")) {
                out.add(Map.of("type", "CUSTOM", "name", "peer_status", "value", state));
            }
            // 远端工具事件只供展示，运行和审批决定仍由本地服务端控制。
            if (kind.equals("message") || r.path("final").asBoolean() || Set.of("completed", "failed", "rejected",
                "canceled", "input-required", "auth-required").contains(state)) {
                for (var id : open) {
                    out.add(Map.of("type", "TEXT_MESSAGE_END", "messageId", id));
                }
                open.clear();
                finished = true;
                out.add(
                    Set.of("failed", "rejected", "canceled").contains(state) ? Map.of("type", "RUN_ERROR", "message",
                        "对端任务 " + state) : Map.of("type", "RUN_FINISHED", "runId", runId, "threadId", threadId));
            }
            return out;
        }

        boolean finished() {
            return finished;
        }

        private void parts(List<Map<String, Object>> out, String id, JsonNode parts, boolean last, boolean append) {
            if (id.isBlank()) {
                return;
            }
            boolean replacing = messages.containsKey(id) && !append;
            if (!append && id.equals(runId + "-final") && !messages.isEmpty()) {
                for (var prior : open) {
                    out.add(Map.of("type", "TEXT_MESSAGE_END", "messageId", prior));
                }
                messages.clear();
                open.clear();
                characters = 0;
                replacing = true;
            }
            if (!messages.containsKey(id) && messages.size() >= 128) {
                throw Problem.bad("PEER_MESSAGE_LIMIT");
            }
            var content = messages.computeIfAbsent(id, k -> new StringBuilder());
            if (replacing) {
                characters -= content.length();
                content.setLength(0);
            }
            if (open.add(id)) {
                out.add(Map.of("type", "TEXT_MESSAGE_START", "messageId", id, "role", "assistant"));
            }
            for (var p : parts) {
                if ("text".equals(p.path("kind").asText()) && !p.path("text").asText().isEmpty()) {
                    String delta = p.get("text").asText();
                    characters += delta.length();
                    if (characters > 262144) {
                        throw Problem.bad("PEER_MESSAGE_LIMIT");
                    }
                    content.append(delta);
                    if (!replacing) {
                        out.add(Map.of("type", "TEXT_MESSAGE_CONTENT", "messageId", id, "delta", delta));
                    }
                }
            }
            if (replacing) {
                out.add(Map.of("type", "MESSAGES_SNAPSHOT", "messages", messages.entrySet().stream()
                    .map(e -> Map.of("role", "assistant", "id", e.getKey(), "content", e.getValue().toString()))
                    .toList()));
            }
            if (last && open.remove(id)) {
                out.add(Map.of("type", "TEXT_MESSAGE_END", "messageId", id));
            }
        }
    }
}
