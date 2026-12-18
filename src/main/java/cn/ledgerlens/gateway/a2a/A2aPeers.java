package cn.ledgerlens.gateway.a2a;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.TrustedEndpoint;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 向当前租户获准访问的 A2A 对端发送研究问题，并转换对端返回的事件流。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v2/peers/{name}")
class A2aPeers {
    private final Map<String, Peer> peers;
    private final NacosAgents discovery;
    private final WebClient http = httpClient();

    A2aPeers(Environment env, NacosAgents discovery) {
        this.discovery = discovery;
        peers = Binder.get(env).bind("ledger.a2a.peers", Bindable.mapOf(String.class, Peer.class)).orElse(Map.of());
        for (var p : peers.values()) {
            if (p.origins() == null || p.origins().isEmpty() || p.tenants() == null || p.tenants().isEmpty()) {
                throw new IllegalArgumentException("Peer requires pinned origins and tenants");
            }
            for (var uri : p.origins()) {
                TrustedEndpoint.requireHttps(uri);
                if (!uri.getPath().matches("/?")) {
                    throw new IllegalArgumentException("Expected origin without path");
                }
            }
            if (!path(p).matches("/[a-zA-Z0-9_/-]+") || path(p).startsWith("//")) {
                throw new IllegalArgumentException("Invalid peer RPC path");
            }
        }
    }

    static WebClient httpClient() {
        var jdk =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return WebClient.builder().clientConnector(new JdkClientHttpConnector(jdk))
            .codecs(c -> c.defaultCodecs().maxInMemorySize(256 * 1024)).build();
    }

    private static String path(Peer p) {
        return Objects.requireNonNullElse(p.path(), "/v2/a2a");
    }

    static Problem unavailable() {
        return new Problem(HttpStatus.BAD_GATEWAY, "A2A_PEER_UNAVAILABLE");
    }

    private Mono<URI> endpoint(String name, JwtAuthenticationToken auth) {
        var p = peers.get(name);
        if (p == null || !p.tenants().contains(Identity.from(auth).tenant())) {
            throw Problem.missing();
        }
        return discovery.origin(p).flatMap(
            origin -> http.get().uri(origin.resolve("/.well-known/agent-card.json")).retrieve()
                .bodyToMono(JsonNode.class).map(card -> {
                    // 对端卡片和注册中心只能缩小部署白名单，不能指定一个新的令牌接收方。
                    URI expected = origin.resolve(path(p));
                    if (!expected.toString().equals(card.path("url").asText()) || !"0.3.0".equals(
                        card.path("protocolVersion").asText()) || !"JSONRPC".equals(
                        card.path("preferredTransport").asText("JSONRPC"))) {
                        throw unavailable();
                    }
                    return expected;
                })).switchIfEmpty(Mono.error(unavailable())).timeout(Duration.ofSeconds(6));
    }

    private Map<String, Object> payload(Query q, String method) {
        var message = new LinkedHashMap<String, Object>();
        message.put("kind", "message");
        message.put("role", "user");
        message.put("messageId", q.messageId());
        message.put("parts", List.of(Map.of("kind", "text", "text", q.question())));
        if (q.contextId() != null) {
            message.put("contextId", q.contextId());
        }
        return Map.of("jsonrpc", "2.0", "id", q.messageId(), "method", method, "params",
            Map.of("message", message, "configuration", Map.of("blocking", true)));
    }

    @PostMapping("/send")
    Mono<JsonNode> send(@PathVariable String name, JwtAuthenticationToken auth, @RequestBody Query q) {
        return endpoint(name, auth).flatMap(
            uri -> http.post().uri(uri).headers(h -> h.setBearerAuth(auth.getToken().getTokenValue()))
                .contentType(MediaType.APPLICATION_JSON).bodyValue(payload(q, "message/send")).retrieve()
                .bodyToMono(JsonNode.class)).timeout(Duration.ofSeconds(30)).map(r -> {
            if (!"2.0".equals(r.path("jsonrpc").asText()) || !q.messageId().equals(r.path("id").asText()) || r.has(
                "error") || !r.has("result")) {
                throw unavailable();
            }
            return r.get("result");
        }).onErrorMap(e -> !(e instanceof Problem), e -> new Problem(HttpStatus.BAD_GATEWAY, "A2A_PEER_UNAVAILABLE", e));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<Map<String, Object>>> stream(@PathVariable String name, JwtAuthenticationToken auth,
        @RequestBody Query q) {
        var reader = new A2aWire.Reader();
        var type = new ParameterizedTypeReference<ServerSentEvent<JsonNode>>() {
        };
        long remaining = auth.getToken().getExpiresAt().toEpochMilli() - System.currentTimeMillis();
        return endpoint(name, auth).flatMapMany(
                uri -> http.post().uri(uri).headers(h -> h.setBearerAuth(auth.getToken().getTokenValue()))
                    .accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(payload(q, "message/stream")).retrieve().bodyToFlux(type)).filter(e -> e.data() != null)
            .map(e -> {
                var rpc = e.data();
                if (!q.messageId().equals(rpc.path("id").asText()) || !"2.0".equals(rpc.path("jsonrpc").asText())) {
                    throw unavailable();
                }
                return rpc;
            }).timeout(Duration.ofSeconds(35)).take(Duration.ofMillis(Math.max(1, Math.min(remaining, 120000))))
            .concatMapIterable(reader::accept).concatWith(Flux.defer(() -> reader.finished() ? Flux.empty()
                : Flux.just(Map.of("type", "RUN_ERROR", "message", "对端流提前结束"))))
            .onErrorResume(e -> {
                FailureLog.warn(A2aPeers.class, e, "Peer event stream interrupted");
                return Flux.just(Map.of("type", "RUN_ERROR", "message", "对端服务不可用"));
            })
            .map(frame -> ServerSentEvent.builder(frame).build());
    }

    /**
     * 指定对端获准使用的地址、路径、服务名以及可访问它的租户。
     *
     * @param origins 允许访问的对端地址列表，未启用服务发现时使用首个地址
     * @param tenants 获准调用该对端的租户标识列表
     * @param path 对端的 JSON-RPC 接口路径，默认使用 {@code /v2/a2a}
     * @param service 在 Nacos 中查找对端实例的服务名，留空时直接使用配置的首个地址
     */
    record Peer(List<URI> origins, List<String> tenants, String path, String service) {
    }

    /**
     * 描述发往另一智能体的问题，携带对端去重和关联会话使用的标识。
     *
     * @param messageId 本条消息的唯一标识，重发时沿用以便对端去重
     * @param contextId 对端会话标识，追问时传回以延续上下文，新会话可省略
     * @param question 发送给对端智能体的问题正文，不能为空白，最长 3000 个字符
     */
    record Query(String messageId, String contextId, String question) {
        Query {
            if (question == null || question.isBlank() || question.length() > 3000 || messageId == null || messageId.isBlank() || messageId.length() > 160 || contextId != null && contextId.length() > 160) {
                throw Problem.bad("INVALID_PEER_MESSAGE");
            }
        }
    }
}
