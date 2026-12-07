package cn.ledgerlens.security.login;

import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 为独立部署的根路径提供工作台首页跳转。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@ConditionalOnProperty(name = "ledger.starter.enabled", havingValue = "false", matchIfMissing = true)
class ReviewHome {
    @GetMapping("/")
    ResponseEntity<Void> home() {
        return ResponseEntity.status(302).location(URI.create("/review/index.html")).build();
    }
}
