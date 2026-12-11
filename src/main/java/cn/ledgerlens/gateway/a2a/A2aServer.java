package cn.ledgerlens.gateway.a2a;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.gateway.GatewayController;
import cn.ledgerlens.gateway.execution.PlatformInput;
import cn.ledgerlens.gateway.execution.PlatformStore;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.ThreadAccess;
import cn.ledgerlens.security.TrustedEndpoint;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 发布智能体名片，并将 A2A 消息发送、查询和订阅请求交给工作台任务队列。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
public class A2aServer {
    private final ThreadAccess threads;
    private final PlatformStore store;
    private final GatewayController gateway;
    private final String publicUrl;
    private final boolean demo;

    A2aServer(ThreadAccess threads, PlatformStore store, GatewayController gateway,
        @Value("${ledger.a2a.public-url:}") String url, Environment env) {
        this.threads = threads;
        this.store = store;
        this.gateway = gateway;
        this.publicUrl = url;
        this.demo = env.acceptsProfiles(Profiles.of("demo"));
        if (!url.isBlank()) {
            TrustedEndpoint.requireHttps(URI.create(url));
        }
    }

    @GetMapping("/.well-known/agent-card.json")
    Map<String, Object> card(HttpServletRequest req) {
        if (publicUrl.isBlank() && !demo) {
            throw Problem.missing();
        }
        var card = new LinkedHashMap<String, Object>();
        card.put("protocolVersion", "0.3.0");
        card.put("name", "LedgerLens");
        card.put("version", "2.0.0");
        card.put("description", "澄衡金融投研与制度复核助手");
        card.put("url", publicUrl.isBlank() ? "http://127.0.0.1:" + req.getLocalPort() + "/v2/a2a" : publicUrl);
        card.put("preferredTransport", "JSONRPC");
        card.put("capabilities", Map.of("streaming", true));
        card.put("defaultInputModes", List.of("text/plain"));
        card.put("defaultOutputModes", List.of("text/plain"));
        card.put("skills", List.of(
            Map.of("id", "research", "name", "投研复核", "description", "查询持仓规则和复核依据", "tags",
                List.of("finance"))));
        card.put("securitySchemes", Map.of("jwt", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT")));
        card.put("security", List.of(Map.of("jwt", List.of())));
        return card;
    }

    public Mono<ServerResponse> handle(JwtAuthenticationToken auth, JsonNode request, long cursor) {
        JsonNode id = request.get("id"), p = request.path("params");
        if (!"2.0".equals(request.path("jsonrpc").asText()) || id == null || !(id.isTextual() || id.isIntegralNumber())) {
            return body(A2aWire.error(null, -32600, "Invalid Request"));
        }
        var who = Identity.from(auth);
        return Mono.defer(() -> {
                String method = request.path("method").asText();
                if (!p.isObject() || cursor < 0) {
                    throw Problem.bad("Invalid params");
                }
                if (method.equals("tasks/get") || method.equals("tasks/cancel") || method.equals("tasks/resubscribe")) {
                    var state = store.state(who, UUID.fromString(p.path("id").asText()));
                    return switch (method) {
                        case "tasks/get" -> body(A2aWire.rpc(id, A2aWire.task(state)));
                        case "tasks/cancel" -> body(A2aWire.error(id, -32002, "Task cannot be canceled"));
                        default -> stream(auth, id, state, cursor, true);
                    };
                }
                if (!method.equals("message/send") && !method.equals("message/stream")) {
                    return body(A2aWire.error(id, -32601, "Method not found"));
                }
                var config = p.path("configuration");
                if (config.hasNonNull("pushNotificationConfig")) {
                    return body(A2aWire.error(id, -32003, "Push notifications are not supported"));
                }
                var modes = config.path("acceptedOutputModes");
                if (modes.isArray() && !modes.isEmpty()) {
                    boolean text = false;
                    for (var mode : modes) {
                        if (Set.of("text/plain", "text/*", "*/*").contains(mode.asText())) {
                            text = true;
                        }
                    }
                    if (!text) {
                        return body(A2aWire.error(id, -32005, "Only text/plain is available"));
                    }
                }
                JsonNode message = p.path("message");
                if (message.hasNonNull("taskId")) {
                    store.state(who, UUID.fromString(message.get("taskId").asText()));
                    return body(A2aWire.error(id, -32004, "Task continuation requires the independent review channel"));
                }
                UUID thread = message.hasNonNull("contextId") ? UUID.fromString(message.get("contextId").asText()) : null;
                if (thread != null) {
                    threads.requireOwner(who, thread);
                }
                UUID run = A2aWire.runId(who, message.path("messageId").asText());
                var req = new PlatformInput.Request(thread, run, A2aWire.text(message), null, null, null, null, null, null);
                store.submit(who, req);
                var state = store.state(who, run);
                if (method.equals("message/stream")) {
                    return stream(auth, id, state, cursor, false);
                }
                if (!p.path("configuration").path("blocking").asBoolean(false) || !active(state)) {
                    return body(A2aWire.rpc(id, A2aWire.task(state)));
                }
                return Flux.interval(Duration.ZERO, Duration.ofMillis(200))
                    .concatMap(t -> Mono.fromCallable(() -> store.state(who, run)).subscribeOn(Schedulers.boundedElastic()),
                        1).takeUntil(s -> !active(s)).take(Duration.ofSeconds(20)).last(state).flatMap(s -> {
                        if (!active(s)) {
                            return body(A2aWire.rpc(id, A2aWire.task(s)));
                        }
                        return body(Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", -32000, "message",
                            "Blocking wait exceeded; continue with tasks/get or tasks/resubscribe", "data",
                            Map.of("taskId", run, "contextId", s.threadId()))));
                    });
            }).subscribeOn(Schedulers.boundedElastic()).doOnError(Problem.class, failure -> {
                if (failure.status().is5xxServerError()) {
                    FailureLog.warn(A2aServer.class, failure, "Agent RPC failed");
                }
            }).onErrorResume(Problem.class,
                e -> e.status() == HttpStatus.FORBIDDEN || e.status() == HttpStatus.TOO_MANY_REQUESTS
                    ? ServerResponse.status(e.status()).bodyValue(Map.of("code", e.getMessage()))
                    : body(A2aWire.error(id, e.status() == HttpStatus.NOT_FOUND ? -32001 : -32602, e.getMessage())))
            .onErrorResume(IllegalArgumentException.class, e -> body(A2aWire.error(id, -32602, "Invalid params")));
    }

    private boolean active(PlatformStore.State s) {
        return Set.of("RUNNING", "QUEUED").contains(s.status());
    }

    private Mono<ServerResponse> stream(JwtAuthenticationToken auth, JsonNode id, PlatformStore.State state,
        long cursor, boolean reconnect) {
        Flux<ServerSentEvent<Map<String, Object>>> events;
        if (reconnect && !active(state)) {
            events = Flux.just(ServerSentEvent.builder(A2aWire.rpc(id, A2aWire.task(state))).build());
        } else {
            var initial = Map.of("kind", "task", "id", state.runId(), "contextId", state.threadId(), "status",
                Map.of("state", "submitted"));
            var history = gateway.events(auth, state.runId(), cursor).map(frame -> {
                var event = A2aWire.update(state.runId(), state.threadId(), Objects.requireNonNull(frame.data()));
                return ServerSentEvent.builder(A2aWire.rpc(id, event)).id(frame.id()).build();
            }).takeUntil(frame -> Boolean.TRUE.equals(((Map<?, ?>) frame.data().get("result")).get("final")));
            events = Flux.concat(Mono.just(ServerSentEvent.builder(A2aWire.rpc(id, initial)).build()), history);
        }
        return ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM)
            .body(events, new ParameterizedTypeReference<ServerSentEvent<Map<String, Object>>>() {
            });
    }

    private Mono<ServerResponse> body(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }
}
