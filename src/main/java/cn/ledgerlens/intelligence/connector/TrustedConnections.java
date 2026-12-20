package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.observability.TraceTasks;
import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.intelligence.Data;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import static cn.ledgerlens.intelligence.IntelligenceService.Caller;

/**
 * 按部署配置限制外部调用的地址、路径和租户，并在发送时附上对应连接的凭据。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class TrustedConnections {
    private static final ScheduledThreadPoolExecutor CLOSER = new ScheduledThreadPoolExecutor(1, r -> {
        var t = new Thread(r, "ledger-connector-timeout");
        t.setDaemon(true);
        return t;
    }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static {
        CLOSER.setRemoveOnCancelPolicy(true);
    }

    private final Map<String, Endpoint> registry;
    private final HttpClient client;

    @org.springframework.beans.factory.annotation.Autowired
    public TrustedConnections(Environment environment) {
        this(Binder.get(environment)
                .bind("ledger.intelligence.connections", Bindable.mapOf(String.class, Endpoint.class)).orElse(Map.of()),
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    TrustedConnections(Map<String, Endpoint> registry, HttpClient client) {
        this.registry = Map.copyOf(registry);
        this.client = client;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    // 输入只允许引用部署时注册的源站和路径。运营侧挂载新工具不能扩展服务器的出网权限。
    public Response send(String connection, String path, Caller actor, String method, Map<String, ?> args,
        Map<String, String> headers, Duration deadline) {
        // 保留专用连接，阻止通用工具、远程知识源和试跑绕过行情映射与只读白名单。
        boolean quote = EnterpriseTools.MARKET_CONNECTION.equals(connection);
        if (quote && (!EnterpriseTools.QUOTE_CHANNEL.equals(actor.channel())
            || !actor.scopes().contains(EnterpriseTools.QUOTE_SCOPE) || !"/mcp".equals(path))) {
            throw Data.denied();
        }
        Endpoint ep = registry.get(connection);
        if (ep == null) {
            throw Data.unavailable("CONNECTION_NOT_CONFIGURED");
        }
        if (ep.tenants() == null || !(ep.tenants().contains("*") || ep.tenants().contains(actor.tenant()))) {
            throw Data.denied();
        }
        if (ep.paths() == null || !ep.paths().contains(path) || !path.matches("/[a-zA-Z0-9/_~.:-]*") || path.contains(
            "..") || path.startsWith("//")) {
            throw Data.denied();
        }
        URI base = ep.origin();
        if (base == null || !"https".equals(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null) {
            throw Data.unavailable("INVALID_TRUSTED_ORIGIN");
        }
        String query = "";
        if (method.equals("GET") && !args.isEmpty()) {
            query = "?" + args.entrySet().stream().map(e -> enc(e.getKey()) + "=" + enc(String.valueOf(e.getValue())))
                .reduce((a, b) -> a + "&" + b).orElse("");
        }
        var req = HttpRequest.newBuilder(base.resolve(path + query)).timeout(deadline)
            .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json")
            .header("X-Ledger-Tenant", actor.tenant()).header("X-Ledger-Subject", actor.user())
            .header("X-Ledger-Scopes", String.join(" ", new TreeSet<>(actor.scopes())))
            .header("X-Ledger-Channel", actor.channel());
        if (ep.token() != null && !ep.token().isBlank()) {
            req.header("Authorization", "Bearer " + ep.token());
        }
        headers.forEach(req::header);
        switch (method) {
            case "POST" -> req.POST(HttpRequest.BodyPublishers.ofString(Data.json(args)));
            case "GET" -> req.GET();
            case "DELETE" -> req.DELETE();
            default -> throw Data.bad("UNSUPPORTED_READ_ADAPTER_METHOD");
        }
        try {
            long started = System.nanoTime();
            var response = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            // 请求头超时并不限制响应体读取，关闭卡住的数据流以回收连接。
            try (InputStream in = response.body()) {
                var deadlineTask = CLOSER.schedule(TraceTasks.capture(() -> {
                    try {
                        in.close();
                    } catch (IOException failure) {
                        FailureLog.warn(TrustedConnections.class, failure, "Connector response stream close failed");
                    }
                }), quote ? deadline.toNanos() - (System.nanoTime() - started) : deadline.toNanos(), TimeUnit.NANOSECONDS);
                byte[] bytes;
                try {
                    bytes = in.readNBytes(512 * 1024 + 1);
                } finally {
                    deadlineTask.cancel(false);
                }
                if (bytes.length > 512 * 1024) {
                    throw Data.unavailable("CONNECTOR_RESPONSE_TOO_LARGE");
                }
                if (response.statusCode() / 100 != 2) {
                    throw Data.unavailable("CONNECTOR_HTTP_" + response.statusCode());
                }
                return new Response(response.statusCode(), new String(bytes, StandardCharsets.UTF_8),
                    response.headers());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "CONNECTOR_INTERRUPTED", ex);
        } catch (IOException ex) {
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "CONNECTOR_UNAVAILABLE", ex);
        }
    }

    /**
     * 描述一个可信服务的地址、路径白名单、租户和连接凭据。
     */
    record Endpoint(URI origin, List<String> paths, List<String> tenants, String token) {
    }

    /**
     * 保留对端状态码、正文和响应头，供连接器校验协议与会话。
     */
    public record Response(int status, String body, HttpHeaders headers) {
        public JsonNode json() {
            return Data.parse(body);
        }
    }
}
