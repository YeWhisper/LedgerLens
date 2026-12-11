package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.intelligence.Data;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;

import static cn.ledgerlens.intelligence.IntelligenceService.Caller;

/**
 * 通过受信连接调用 MCP 或 OpenAPI 工具，并校验对端返回的协议结果。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class EnterpriseTools {
    private final TrustedConnections http;

    public EnterpriseTools(TrustedConnections http) {
        this.http = http;
    }

    private static Map<String, Object> rpc(int id, String method, Object params) {
        return Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params);
    }

    static JsonNode rpcResult(TrustedConnections.Response r, int id) {
        List<JsonNode> replies = new ArrayList<>();
        if (r.headers().firstValue("Content-Type").orElse("").contains("text/event-stream")) {
            for (String event : r.body().replace("\r\n", "\n").split("\n\n")) {
                var data = event.lines().filter(x -> x.startsWith("data:")).map(x -> x.substring(5).strip())
                    .reduce((a, b) -> a + "\n" + b).orElse("");
                if (!data.isBlank()) {
                    replies.add(Data.parse(data));
                }
            }
        } else {
            replies.add(r.json());
        }
        for (var node : replies) {
            if (node.path("id").isInt() && node.path("id").asInt() == id && node.has("result")) {
                return node.get("result");
            }
        }
        throw Data.unavailable("MCP_INVALID_RESPONSE");
    }

    public String execute(JsonNode tool, Caller caller, Map<String, Object> args, String invocationId, int timeout) {
        String kind = tool.path("kind").asText("API");
        Duration d = Duration.ofSeconds(timeout);
        String conn = tool.path("connection").asText(), path = tool.path("path").asText();
        if (kind.equals("MCP")) {
            return mcp(conn, path, tool.path("operation").asText(), args, caller, invocationId, d, false);
        }
        Map<String, ?> body = args;
        if (kind.equals("SCRIPT")) {
            String script = tool.path("operation").asText();
            if (!script.matches("[a-z][a-z0-9_-]{0,63}")) {
                throw Data.bad("INVALID_SCRIPT_ID");
            }
            body = Map.of("scriptId", script, "input", args);
        } else if (!kind.equals("API")) {
            throw Data.bad("UNKNOWN_TOOL_KIND");
        }
        return Data.cut(http.send(conn, path, caller, tool.path("method").asText("POST"), body,
            Map.of("Idempotency-Key", invocationId), d).body(), 12000);
    }

    void probe(JsonNode tool, Caller who) {
        if (!"MCP".equals(tool.path("kind").asText())) {
            throw Data.bad("MCP_REQUIRED");
        }
        for (var scope : tool.path("requiredScopes")) {
            if (!who.scopes().contains(scope.asText())) {
                throw Data.denied();
            }
        }
        mcp(tool.path("connection").asText(), tool.path("path").asText(), tool.path("operation").asText(), Map.of(),
            who, "probe", Duration.ofSeconds(3), true);
    }

    private String mcp(String conn, String path, String operation, Map<String, Object> args, Caller c, String id,
        Duration d, boolean probe) {
        var init = rpc(1, "initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(), "clientInfo",
            Map.of("name", "ledgerlens", "version", "2")));
        var hello = http.send(conn, path, c, "POST", init, Map.of(), d);
        String protocol = rpcResult(hello, 1).path("protocolVersion").asText();
        if (!Set.of("2025-03-26", "2025-06-18", "2025-11-25").contains(protocol)) {
            throw Data.unavailable("MCP_PROTOCOL_MISMATCH");
        }
        var headers = new HashMap<String, String>();
        hello.headers().firstValue("Mcp-Session-Id").ifPresent(v -> headers.put("Mcp-Session-Id", v));
        headers.put("MCP-Protocol-Version", protocol);
        try {
            http.send(conn, path, c, "POST", Map.of("jsonrpc", "2.0", "method", "notifications/initialized"), headers,
                d);
            String cursor = "";
            boolean found = false;
            for (int page = 0; page < 12; page++) {
                var list = rpc(2 + page, "tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor));
                var data = rpcResult(http.send(conn, path, c, "POST", list, headers, d), 2 + page);
                for (var candidate : data.path("tools")) {
                    if (operation.equals(candidate.path("name").asText())) {
                        found = true;
                    }
                }
                cursor = data.path("nextCursor").asText("");
                if (found || cursor.isEmpty()) {
                    break;
                }
            }
            if (!found) {
                throw Data.unavailable("MCP_TOOL_NOT_ADVERTISED");
            }
            if (probe) {
                return "AVAILABLE";
            }
            headers.put("Idempotency-Key", id);
            var call = rpc(20, "tools/call", Map.of("name", operation, "arguments", args));
            var result = rpcResult(http.send(conn, path, c, "POST", call, headers, d), 20);
            if (result.path("isError").asBoolean()) {
                throw Data.unavailable("MCP_TOOL_FAILED");
            }
            return Data.cut(
                Data.json(result.has("structuredContent") ? result.get("structuredContent") : result.path("content")),
                12000);
        } finally {
            if (headers.containsKey("Mcp-Session-Id")) {
                try {
                    http.send(conn, path, c, "DELETE", Map.of(), headers, d);
                } catch (RuntimeException failure) {
                    FailureLog.warn(EnterpriseTools.class, failure, "MCP session close failed, remote TTL will release it");
                }
            }
        }
    }
}
