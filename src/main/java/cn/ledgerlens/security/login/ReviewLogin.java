package cn.ledgerlens.security.login;

import io.agentscope.core.model.Model;
import java.net.URI;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 提供工作台登录所需的 OIDC 参数、本机登录选项和当前模型名称。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
class ReviewLogin {
    private final Configuration config;

    ReviewLogin(Environment env, Model model) {
        String auth = env.getProperty("PRODUCT_OIDC_AUTHORIZATION_URI", "");
        String token = env.getProperty("PRODUCT_OIDC_TOKEN_URI", "");
        String client = env.getProperty("PRODUCT_OIDC_CLIENT_ID", "");
        if (!(auth.isBlank() && token.isBlank() && client.isBlank())
            && (!https(auth) || !https(token) || client.isBlank())) {
            throw new IllegalArgumentException("Configure both HTTPS OIDC endpoints and the public client ID");
        }
        boolean accounts = env.matchesProfiles("accounts");
        config = new Configuration(accounts ? "" : auth, accounts ? "" : token, accounts ? "" : client,
            env.getProperty("PRODUCT_OIDC_SCOPES", "openid research"), env.getProperty("ledger.product.instance-id", ""),
            model.getModelName(), accounts);
    }

    private boolean https(String value) {
        URI uri = URI.create(value);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null;
    }

    @GetMapping("/review/config")
    ResponseEntity<Configuration> config() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(config);
    }

    /**
     * 浏览器启动登录流程及展示模型名称使用的公开配置。
     */
    record Configuration(String authorizationUri, String tokenUri, String clientId, String scopes, String instanceId,
                         String defaultModel, boolean passwordLogin) {}
}
