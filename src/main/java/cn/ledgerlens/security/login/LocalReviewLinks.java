package cn.ledgerlens.security.login;

import cn.ledgerlens.shared.Problem;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 本机启动器已持有签名身份。地址栏只经过一次性随机票据，访问令牌在请求体中交付。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@Profile("demo")
@ConditionalOnProperty(name = "ledger.product.local-login", havingValue = "true")
class LocalReviewLinks {
    /**
     * 在服务端短期保存待交换的访问令牌和失效时间。
     */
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

    /**
     * 浏览器提交的一次性登录票据，用于换取对应会话的令牌。
     */
    record Ticket(UUID ticket) {}

    @PostMapping(value = "/review/exchange", consumes = "application/json")
    synchronized ResponseEntity<Map<String, String>> exchange(@RequestBody Ticket request) {
        // 在同一把锁下取出并删除票据，并发的第二次兑换会得到空值。
        var link = pending.remove(request.ticket());
        if (link == null || !link.expires().isAfter(Instant.now()))
            throw new Problem(org.springframework.http.HttpStatus.UNAUTHORIZED, "LOGIN_LINK_EXPIRED");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("access_token", link.token()));
    }
}
