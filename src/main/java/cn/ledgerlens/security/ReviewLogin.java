package cn.ledgerlens.security;

import cn.ledgerlens.shared.Problem;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@RestController
class ReviewLogin {
    private final Configuration config;

    ReviewLogin(Environment env) {
        String auth = env.getProperty("PRODUCT_OIDC_AUTHORIZATION_URI", "");
        String token = env.getProperty("PRODUCT_OIDC_TOKEN_URI", "");
        String client = env.getProperty("PRODUCT_OIDC_CLIENT_ID", "");
        if (!(auth.isBlank() && token.isBlank() && client.isBlank())
            && (!https(auth) || !https(token) || client.isBlank()))
            throw new IllegalArgumentException("Configure both HTTPS OIDC endpoints and the public client ID");
        config = new Configuration(auth, token, client, env.getProperty("PRODUCT_OIDC_SCOPES", "openid research"),
            env.getProperty("ledger.product.instance-id", ""));
    }

    private boolean https(String value) {
        URI uri = URI.create(value);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null;
    }

    @GetMapping("/review/config")
    ResponseEntity<Configuration> config() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(config);
    }

    record Configuration(String authorizationUri, String tokenUri, String clientId, String scopes, String instanceId) {}
}

@RestController
@ConditionalOnProperty(name = "ledger.starter.enabled", havingValue = "false", matchIfMissing = true)
class ReviewHome {
    @GetMapping("/")
    ResponseEntity<Void> home() {
        return ResponseEntity.status(302).location(URI.create("/review/index.html")).build();
    }
}

/** 本机启动器已持有签名身份。地址栏只经过一次性随机票据，访问令牌在请求体中交付。 */
@RestController
@Profile("demo")
@ConditionalOnProperty(name = "ledger.product.local-login", havingValue = "true")
class LocalReviewLinks {
    private record Link(String token, Instant expires) {}
    private final Map<UUID, Link> pending = new HashMap<>();

    @PostMapping("/v1/session/links")
    synchronized ResponseEntity<Map<String, UUID>> issue(JwtAuthenticationToken user) {
        Instant now = Instant.now();
        pending.values().removeIf(link -> !link.expires().isAfter(now));
        if (pending.size() >= 64) throw new Problem(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_LOGIN_LINKS");
        UUID ticket = UUID.randomUUID();
        pending.put(ticket, new Link(user.getToken().getTokenValue(), now.plusSeconds(60)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("ticket", ticket));
    }

    record Ticket(UUID ticket) {}

    @PostMapping(value = "/review/exchange", consumes = "application/json")
    synchronized ResponseEntity<Map<String, String>> exchange(@RequestBody Ticket request) {
        var link = pending.remove(request.ticket());
        if (link == null || !link.expires().isAfter(Instant.now()))
            throw new Problem(org.springframework.http.HttpStatus.UNAUTHORIZED, "LOGIN_LINK_EXPIRED");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("access_token", link.token()));
    }
}
