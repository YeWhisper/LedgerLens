package cn.ledgerlens.gateway;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.gateway.a2a.A2aServer;
import cn.ledgerlens.gateway.a2a.A2aWire;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.Jackson2JsonDecoder;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServletHttpHandlerAdapter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.reactive.function.server.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * AG-UI 使用 WebFlux 写 SSE，与 MVC 业务接口共用端口和鉴权过滤器。阻塞 JDBC 操作切换到有界线程池。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Configuration
class StreamGateway {
    private static Mono<ServerResponse> error(HttpStatusCode status, String code) {
        return ServerResponse.status(status)
            .bodyValue(Map.of("code", java.util.Objects.toString(code, "INVALID_REQUEST")));
    }

    @Bean
    HttpHandler ledgerStreams(GatewayController api, A2aServer a2a, ObjectMapper json) {
        var decoder = new Jackson2JsonDecoder(json);
        decoder.setMaxInMemorySize(64 * 1024);
        var strategies =
            HandlerStrategies.builder().codecs(codecs -> codecs.defaultCodecs().jackson2JsonDecoder(decoder)).build();
        RouterFunction<ServerResponse> route = RouterFunctions.route(RequestPredicates.method(HttpMethod.POST), req -> {
            HttpServletRequest servlet = ServerHttpRequestDecorator.getNativeRequest(req.exchange().getRequest());
            if (servlet.getPathInfo() != null && !"/".equals(servlet.getPathInfo())) {
                return ServerResponse.notFound().build();
            }
            if (!(servlet.getUserPrincipal() instanceof JwtAuthenticationToken auth)) {
                return ServerResponse.status(401).build();
            }
            if ("/v2/a2a".equals(servlet.getServletPath())) {
                long cursor;
                try {
                    cursor = Long.parseLong(
                        java.util.Objects.requireNonNullElse(req.headers().firstHeader("Last-Event-ID"), "0"));
                } catch (NumberFormatException e) {
                    return error(HttpStatus.BAD_REQUEST, "INVALID_CURSOR");
                }
                return req.bodyToMono(JsonNode.class).switchIfEmpty(Mono.error(new DecodingException("Empty body")))
                    .flatMap(body -> a2a.handle(auth, body, cursor)).onErrorResume(DecodingException.class,
                        e -> ServerResponse.ok().bodyValue(A2aWire.error(null, -32700, "Parse error")))
                    .onErrorResume(DataBufferLimitException.class,
                        e -> error(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE"));
            }
            return req.bodyToMono(JsonNode.class).switchIfEmpty(Mono.error(Problem.bad("INVALID_BODY"))).flatMap(
                    body -> Mono.fromCallable(() -> api.streaming(auth, body)).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(events -> ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(events,
                    new org.springframework.core.ParameterizedTypeReference<org.springframework.http.codec.ServerSentEvent<JsonNode>>() {
                    })).doOnError(failure -> {
                    if (failure instanceof Problem problem && problem.status().is5xxServerError()
                        || failure instanceof ResponseStatusException status && status.getStatusCode().is5xxServerError()) {
                        FailureLog.warn(StreamGateway.class, failure, "Gateway stream request failed");
                    }
                }).onErrorResume(Problem.class, e -> error(e.status(), e.getMessage()))
                .onErrorResume(DataBufferLimitException.class,
                    e -> error(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE"))
                .onErrorResume(DecodingException.class, e -> error(HttpStatus.BAD_REQUEST, "INVALID_BODY"))
                .onErrorResume(ResponseStatusException.class, e -> error(e.getStatusCode(), e.getReason()));
        });
        return RouterFunctions.toHttpHandler(route, strategies);
    }

    @Bean
    ServletRegistrationBean<ServletHttpHandlerAdapter> agUi(HttpHandler ledgerStreams) {
        return register(ledgerStreams, "agUiStream", "/v2/ag-ui/*");
    }

    @Bean
    ServletRegistrationBean<ServletHttpHandlerAdapter> a2aStream(HttpHandler ledgerStreams) {
        return register(ledgerStreams, "a2aStream", "/v2/a2a/*");
    }

    private ServletRegistrationBean<ServletHttpHandlerAdapter> register(HttpHandler handler, String name, String path) {
        var registration = new ServletRegistrationBean<>(new ServletHttpHandlerAdapter(handler), path);
        registration.setName(name);
        registration.setLoadOnStartup(1);
        registration.setAsyncSupported(true);
        return registration;
    }
}
