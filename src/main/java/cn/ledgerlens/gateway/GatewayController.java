package cn.ledgerlens.gateway;

import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.gateway.execution.PlatformInput;
import cn.ledgerlens.gateway.execution.PlatformStore;
import cn.ledgerlens.intelligence.context.PolicyResearch;
import cn.ledgerlens.research.HoldingChanges.Focus;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.SessionValidity;
import cn.ledgerlens.shared.InputPrivacy;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static cn.ledgerlens.gateway.execution.PlatformInput.Request;

/**
 * 受理研究助手请求，提供运行状态、会话历史和按游标重放的事件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v2")
public class GatewayController {
    private final PlatformStore store;
    private final RunSignals signals;
    private final SessionValidity sessions;
    private final PolicyResearch research;
    private final ObjectMapper json;
    private final Semaphore clients = new Semaphore(96);

    GatewayController(PlatformStore store, ObjectMapper json, PolicyResearch research, RunSignals signals,
        SessionValidity sessions) {
        this.sessions = sessions;
        this.signals = signals;
        this.store = store;
        this.json = json;
        this.research = research;
    }

    /**
     * 预览请求只接受报告定位信息和检索问题，不触发外部推理或创建对话。
     *
     * @param focus 要比较的本期报告、基准报告和证券代码
     * @param question 用于检索相关制度条款的用户问题，最长 3000 个字符
     */
    record Preview(Focus focus, String question) {
    }

    @PostMapping("/runs/research-preview")
    PolicyResearch.Investigation preview(JwtAuthenticationToken auth, @RequestBody Preview body) {
        if (body.focus() == null || body.question() == null || body.question().length() > 3000) {
            throw Problem.bad("INVALID_RESEARCH_FOCUS");
        }
        return research.investigate(Identity.from(auth), body.focus(), InputPrivacy.redact(body.question(), 3000), null);
    }

    /**
     * 提交研究请求，返回运行状态或暂存凭证。
     * @param auth 身份验证
     * @param body 请求体
     * @param waitSeconds 等待秒数
     * @return 运行状态或暂存凭证
     * @throws InterruptedException 如果等待中断
     */
    @PostMapping("/runs")
    ResponseEntity<?> submit(JwtAuthenticationToken auth, @RequestBody Request body,
        @RequestParam(defaultValue = "0") int waitSeconds) throws InterruptedException {
        if (waitSeconds < 0 || waitSeconds > 20) {
            throw Problem.bad("WAIT_RANGE");
        }
        Identity who = Identity.from(auth);
        var ticket = store.submit(who, body);
        var location = java.net.URI.create("/v2/runs/" + ticket.runId());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
        while (System.nanoTime() < until) {
            var state = store.state(who, ticket.runId());
            if (Set.of("DONE", "FAILED", "PAUSED").contains(state.status())) {
                return ResponseEntity.ok().location(location).body(state);
            }
            Thread.sleep(150);
        }
        return ResponseEntity.accepted().location(location).body(ticket);
    }

    @PostMapping(value = "/text", consumes = "text/plain")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PlatformStore.Ticket text(JwtAuthenticationToken auth, @RequestBody String question,
        @RequestParam(required = false) UUID threadId) {
        return store.submit(Identity.from(auth),
            new Request(threadId, null, question, null, null, null, null, null, null));
    }

    @PostMapping("/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PlatformStore.Ticket messages(JwtAuthenticationToken auth, @RequestBody JsonNode envelope) {
        return store.submit(Identity.from(auth), adapt(envelope));
    }

    Flux<ServerSentEvent<JsonNode>> streaming(JwtAuthenticationToken auth, @RequestBody JsonNode envelope) {
        var id = store.submit(Identity.from(auth), adapt(envelope)).runId();
        return events(auth, id, 0);
    }

    // 仅接受最后一条用户消息。系统指令和“历史助手回复”都从受信配置/服务端会话取得。
    private Request adapt(JsonNode envelope) {
        if (!envelope.isObject()) {
            throw Problem.bad("INVALID_ENVELOPE");
        }
        JsonNode props = envelope.path("forwardedProps");
        if (!props.isMissingNode() && !props.isObject()) {
            throw Problem.bad("INVALID_FORWARDED_PROPS");
        }
        ObjectNode data = props.isObject() ? ((ObjectNode) props).deepCopy() : json.createObjectNode();
        for (String field : List.of("threadId", "runId")) {
            if (envelope.hasNonNull(field)) {
                data.set(field, envelope.get(field));
            }
        }
        data.put("question", PlatformInput.lastUserMessage(envelope.get("messages")));
        try {
            return json.convertValue(data, Request.class);
        } catch (IllegalArgumentException e) {
            throw Problem.bad("INVALID_ENVELOPE", e);
        }
    }

    @GetMapping("/runs/{id}")
    PlatformStore.State state(JwtAuthenticationToken auth, @PathVariable UUID id) {
        return store.state(Identity.from(auth), id);
    }

    @GetMapping("/threads")
    List<Map<String, Object>> threads(JwtAuthenticationToken auth) {
        return store.threads(Identity.from(auth));
    }

    @GetMapping("/threads/{id}")
    List<Map<String, Object>> history(JwtAuthenticationToken auth, @PathVariable UUID id) {
        return store.history(Identity.from(auth), id);
    }

    @GetMapping("/runs/{id}/timeline")
    List<PlatformStore.Frame> timeline(JwtAuthenticationToken auth, @PathVariable UUID id,
        @RequestParam(defaultValue = "0") long after) {
        var who = Identity.from(auth);
        store.state(who, id);
        return store.frames(who, id, after);
    }

    @GetMapping(value = "/runs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<Flux<ServerSentEvent<JsonNode>>> subscribe(JwtAuthenticationToken auth, @PathVariable UUID id,
        @RequestHeader(value = "Last-Event-ID", defaultValue = "0") long after) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
            .header("Cache-Control", "no-store, no-transform").header("X-Accel-Buffering", "no")
            .body(events(auth, id, after));
    }

    public Flux<ServerSentEvent<JsonNode>> events(JwtAuthenticationToken auth, UUID id, long after) {
        if (after < 0) {
            throw Problem.bad("INVALID_CURSOR");
        }
        var who = Identity.from(auth);
        store.state(who, id);
        Duration life = Duration.between(Instant.now(), auth.getToken().getExpiresAt());
        if (life.isNegative() || life.isZero()) {
            throw new Problem(HttpStatus.UNAUTHORIZED, "TOKEN_EXPIRED");
        }
        return Flux.defer(() -> {
            if (!clients.tryAcquire()) {
                return Flux.error(new Problem(HttpStatus.TOO_MANY_REQUESTS, "STREAM_LIMIT"));
            }
            var cursor = new AtomicLong(after);
            var watch = signals.watch(id);
            // 先读终态再读事件，避免把“终态已提交、终态事件尚未查询”误判成已消费完毕。
            var finished = new AtomicBoolean();
            return Flux.defer(() -> {
                    if (!watch.due()) {
                        return Flux.<PlatformStore.Frame>empty();
                    }
                    if (!sessions.active(auth.getToken())) {
                        finished.set(true);
                        return Flux.empty();
                    }
                    var state = store.state(who, id);
                    var page = store.frames(who, id, cursor.get());
                    if (!page.isEmpty()) {
                        // 单次查询有分页上限，重连积压的事件需要连续补读到空页。
                        watch.request();
                    } else if (Set.of("DONE", "FAILED").contains(state.status())) {
                        finished.set(true);
                    }
                    return Flux.fromIterable(page);
                }).subscribeOn(Schedulers.boundedElastic())
                .repeatWhen(done -> done.delayElements(Duration.ofMillis(200)).takeWhile(n -> !finished.get()))
                // 慢客户端可能仍在消费上一页，发送每帧前都要看到其他实例已提交的撤销。
                .takeWhile(frame -> sessions.active(auth.getToken()))
                .takeUntil(f -> Set.of("RUN_FINISHED", "RUN_ERROR").contains(f.event().path("type").asText()))
                .map(f -> {
                    cursor.set(f.id());
                    return ServerSentEvent.builder(f.event()).id(Long.toString(f.id())).build();
                }).takeUntilOther(Mono.delay(life.compareTo(Duration.ofMinutes(5)) < 0 ? life : Duration.ofMinutes(5)))
                .doFinally(signal -> {
                    watch.close();
                    clients.release();
                });
        });
    }
}
