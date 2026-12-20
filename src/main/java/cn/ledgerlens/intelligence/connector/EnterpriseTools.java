package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.intelligence.Data;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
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
    public static final String QUOTE_SCOPE = "market.read";
    static final String MARKET_CONNECTION = "holding-market-data";
    static final String QUOTE_CHANNEL = "holding-quote";
    private static final Duration QUOTE_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration MAX_AGE = Duration.ofMinutes(5);
    private final TrustedConnections http;
    private final List<Symbol> symbols;

    public EnterpriseTools(TrustedConnections http) {
        this(http, null);
    }

    @Autowired
    public EnterpriseTools(TrustedConnections http, Environment environment) {
        this.http = http;
        this.symbols = environment == null ? List.of() : Binder.get(environment)
            .bind("ledger.intelligence.market-symbols", Bindable.listOf(Symbol.class)).orElse(List.of());
    }

    /** 部署侧唯一证券映射，不接受问题、模型或客户端指定的市场代码。 */
    public record Symbol(String tenant, String instrument, String currency, String symbol, String source) {
    }

    /** 只归档已验证的单价、供应商代码和时点，不把原始 MCP 内容带入会话。 */
    public record Quote(String status, String source, String symbol, String price, String currency, String asOf,
                        String checkedAt) {
        public static Quote missing(String status) {
            return new Quote(status, null, null, null, null, null, null);
        }
    }

    public Quote quote(Caller caller, UUID run, String instrument, String currency) {
        // 查看报告不自动获得行情权限。缺少独立授权时不向供应商发送证券代码。
        if (!caller.scopes().containsAll(Set.of("research", QUOTE_SCOPE))) {
            return Quote.missing("未授权行情");
        }
        var matches = symbols.stream().filter(s -> caller.tenant().equals(s.tenant())
            && instrument.equals(s.instrument()) && currency.equals(s.currency())).limit(2).toList();
        if (matches.size() != 1 || matches.get(0).symbol() == null
            || !matches.get(0).symbol().matches("[A-Za-z0-9._:-]{1,64}")
            || matches.get(0).source() == null || matches.get(0).source().isBlank()
            || matches.get(0).source().length() > 80) {
            return Quote.missing("无唯一行情映射");
        }
        String symbol = matches.get(0).symbol();
        var reader = new Caller(caller.tenant(), caller.user(), Set.of(QUOTE_SCOPE), QUOTE_CHANNEL);
        try {
            long start = System.nanoTime();
            String raw = mcp(MARKET_CONNECTION, "/mcp", "get_quote", Map.of("symbol", symbol),
                reader, run + "-quote", QUOTE_TIMEOUT, false, true);
            if (System.nanoTime() - start > QUOTE_TIMEOUT.toNanos()) {
                return Quote.missing("行情超时");
            }
            var data = Data.parse(raw);
            String price = data.path("price").textValue();
            if (!symbol.equals(data.path("symbol").textValue()) || !currency.equals(data.path("currency").textValue())
                || price == null || !price.matches("[0-9]{1,16}([.][0-9]{1,12})?")
                || new BigDecimal(price).signum() <= 0) {
                return Quote.missing("行情数据不匹配");
            }
            Instant asOf = Instant.parse(data.path("asOf").asText(""));
            Instant now = Instant.now();
            // 以取证时刻校验报价新鲜度。未来或过期报价只留下缺失原因，快照判限仍有效。
            if (asOf.isAfter(now) || asOf.isBefore(now.minus(MAX_AGE))) {
                return Quote.missing("行情过期或时点异常");
            }
            return new Quote("取证时有效", matches.get(0).source(), symbol, price, currency,
                asOf.toString(), now.toString());
        } catch (RuntimeException failure) {
            FailureLog.warn(EnterpriseTools.class, failure, "Optional quote unavailable for run {}", run);
            return Quote.missing("行情不可用");
        }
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
            return mcp(conn, path, tool.path("operation").asText(), args, caller, invocationId, d, false, false);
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
            who, "probe", Duration.ofSeconds(3), true, false);
    }

    private String mcp(String conn, String path, String operation, Map<String, Object> args, Caller c, String id,
        Duration d, boolean probe, boolean quote) {
        // 行情握手、工具分页、调用和会话清理共用一次超时预算，防止分页拖住归因任务。
        long deadline = System.nanoTime() + d.toNanos();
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
                remaining(d, deadline, quote));
            String cursor = "";
            boolean found = false;
            for (int page = 0; page < 12; page++) {
                var list = rpc(2 + page, "tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor));
                var data = rpcResult(http.send(conn, path, c, "POST", list, headers, remaining(d, deadline, quote)), 2 + page);
                for (var candidate : data.path("tools")) {
                    if (operation.equals(candidate.path("name").asText())) {
                        var annotations = candidate.path("annotations");
                        if (quote && (!annotations.path("readOnlyHint").booleanValue()
                            || annotations.path("destructiveHint").asBoolean())) {
                            throw Data.denied();
                        }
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
            var result = rpcResult(http.send(conn, path, c, "POST", call, headers, remaining(d, deadline, quote)), 20);
            if (result.path("isError").asBoolean()) {
                throw Data.unavailable("MCP_TOOL_FAILED");
            }
            if (quote) {
                return Data.json(result.path("structuredContent"));
            }
            return Data.cut(
                Data.json(result.has("structuredContent") ? result.get("structuredContent") : result.path("content")),
                12000);
        } finally {
            if (headers.containsKey("Mcp-Session-Id")) {
                try {
                    http.send(conn, path, c, "DELETE", Map.of(), headers, remaining(d, deadline, quote));
                } catch (RuntimeException failure) {
                    FailureLog.warn(EnterpriseTools.class, failure, "MCP session close failed, remote TTL will release it");
                }
            }
        }
    }

    private static Duration remaining(Duration timeout, long deadline, boolean quote) {
        if (!quote) {
            return timeout;
        }
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw Data.unavailable("QUOTE_TIMEOUT");
        }
        return Duration.ofNanos(nanos);
    }
}
