package cn.ledgerlens.gateway.a2a;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.security.TrustedEndpoint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

/**
 * Nacos 2.x Naming API。注册/续约使用临时实例，消费方每次重新发现并过滤部署允许的地址。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
class NacosAgents {
    private final Config cfg;
    private final String publicUrl;
    private final WebClient http = A2aPeers.httpClient();
    private final ObjectMapper json;
    private final Object registrationLock = new Object();
    private String token = "";
    private Instant refresh = Instant.EPOCH;
    private boolean registered;

    NacosAgents(Environment env, ObjectMapper json) {
        cfg = Binder.get(env).bind("ledger.a2a.nacos", Bindable.of(Config.class)).orElse(null);
        publicUrl = env.getProperty("ledger.a2a.public-url", "");
        this.json = json;
        if (cfg != null) {
            Objects.requireNonNull(cfg.origin());
            TrustedEndpoint.requireHttps(cfg.origin());
            if (cfg.service() != null && (publicUrl.isBlank() || cfg.ip() == null || cfg.port() == null || cfg.port() < 1 || cfg.port() > 65535)) {
                throw new IllegalArgumentException("Nacos registration requires public-url, instance IP and port");
            }
        }
    }

    private String group() {
        return Objects.requireNonNullElse(cfg.group(), "DEFAULT_GROUP");
    }

    private String credential() {
        synchronized (registrationLock) {
            if (cfg.username() == null || cfg.username().isBlank()) {
                return "";
            }
            if (Instant.now().isBefore(refresh)) {
                return token;
            }
            var form = new LinkedMultiValueMap<String, String>();
            form.add("username", cfg.username());
            form.add("password", cfg.password());
            var data =
                http.post().uri(cfg.origin().resolve("/nacos/v1/auth/users/login")).body(BodyInserters.fromFormData(form))
                    .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(4));
            if (data == null || data.path("accessToken").asText().isBlank()) {
                throw A2aPeers.unavailable();
            }
            token = data.get("accessToken").asText();
            refresh = Instant.now().plusSeconds(Math.max(1, data.path("tokenTtl").asInt(60) - 30));
            return token;
        }
    }

    private URI uri(String path, Map<String, ?> params, String service) {
        var b = UriComponentsBuilder.fromUri(cfg.origin().resolve("/nacos/v1/ns/instance" + path))
            .queryParam("groupName", group()).queryParam("serviceName", service);
        if (cfg.namespace() != null) {
            b.queryParam("namespaceId", cfg.namespace());
        }
        String access = credential();
        if (!access.isEmpty()) {
            b.queryParam("accessToken", access);
        }
        params.forEach(b::queryParam);
        return b.build().encode().toUri();
    }

    Mono<URI> origin(A2aPeers.Peer peer) {
        URI primary = peer.origins().get(0);
        if (peer.service() == null || peer.service().isBlank()) {
            return Mono.just(primary);
        }
        if (cfg == null) {
            return Mono.just(primary);
        }
        return Mono.fromCallable(() -> uri("/list", Map.of("healthyOnly", true), peer.service()))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(u -> http.get().uri(u).retrieve().bodyToMono(JsonNode.class)).timeout(Duration.ofSeconds(5))
            .map(data -> {
                var allowed = new ArrayList<URI>();
                for (var i : data.path("hosts")) {
                    if (i.path("healthy").asBoolean() && i.path("enabled").asBoolean()) {
                        String discovered = i.at("/metadata/a2aOrigin").asText();
                        for (URI pinned : peer.origins()) {
                            if (pinned.resolve("/").toString().equals(discovered)) {
                                allowed.add(pinned);
                            }
                        }
                    }
                }
                return allowed;
            }).onErrorResume(e -> {
                FailureLog.warn(NacosAgents.class, e, "Nacos discovery failed, using configured peer");
                return Mono.just(new ArrayList<>(List.of(primary)));
            }).flatMap(
                ok -> ok.isEmpty() ? Mono.error(A2aPeers.unavailable())
                    : Mono.just(ok.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(ok.size()))));
    }

    private LinkedHashMap<String, Object> instance() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("ip", cfg.ip());
        fields.put("port", cfg.port());
        fields.put("ephemeral", true);
        return fields;
    }

    @Scheduled(fixedDelay = 5000)
    void registerOrBeat() {
        synchronized (registrationLock) {
            if (cfg == null || cfg.service() == null) {
                return;
            }
            try {
                var fields = instance();
                if (!registered) {
                    fields.put("metadata",
                        json.writeValueAsString(Map.of("a2aOrigin", URI.create(publicUrl).resolve("/").toString())));
                    http.post().uri(uri("", fields, cfg.service())).retrieve().toBodilessEntity()
                        .block(Duration.ofSeconds(4));
                    registered = true;
                } else {
                    var beat = new LinkedHashMap<>(fields);
                    beat.put("serviceName", group() + "@@" + cfg.service());
                    beat.put("cluster", "DEFAULT");
                    fields.put("beat", json.writeValueAsString(beat));
                    var result = http.put().uri(uri("/beat", fields, cfg.service())).retrieve().bodyToMono(JsonNode.class)
                        .block(Duration.ofSeconds(4));
                    registered = result != null && result.path("code").asInt() == 10200;
                }
            } catch (Exception e) {
                registered = false;
                FailureLog.warn(NacosAgents.class, e, "Nacos registration will retry");
            }
        }
    }

    @PreDestroy
    void deregister() {
        synchronized (registrationLock) {
            if (!registered) {
                return;
            }
            try {
                http.delete().uri(uri("", instance(), cfg.service())).retrieve().toBodilessEntity()
                    .block(Duration.ofSeconds(3));
            } catch (RuntimeException e) {
                FailureLog.warn(NacosAgents.class, e, "Nacos will expire the ephemeral instance");
            }
        }
    }

    /**
     * 保存 Nacos 实例注册、续约和发现所需的部署参数。
     *
     * @param origin Nacos 服务端的 HTTPS 基础地址，用于登录、注册和发现实例
     * @param namespace 注册和查询服务时使用的 Nacos 命名空间标识
     * @param group 服务所在的分组，未指定时使用 {@code DEFAULT_GROUP}
     * @param username 向 Nacos 申请访问令牌的用户名，留空时跳过登录
     * @param password 与 Nacos 登录用户名配套的密码
     * @param service 本地智能体在 Nacos 注册的服务名，未配置时不注册本实例
     * @param ip 本实例向 Nacos 登记的 IP 地址
     * @param port 本实例向 Nacos 登记的服务端口，取值范围为 1 至 65535
     */
    record Config(URI origin, String namespace, String group, String username, String password, String service,
                  String ip, Integer port) {
    }
}
