package cn.ledgerlens.security.login;

import cn.ledgerlens.security.Identity;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 浏览器提交账号密码。只有通过校验的数据库身份才会得到工作台访问令牌。 */
@RestController
@Profile("accounts")
class AccountLoginController {
    private final WorkbenchAccounts accounts;
    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;

    AccountLoginController(WorkbenchAccounts accounts, JwtEncoder encoder,
        @Value("${ledger.issuer}") String issuer, @Value("${ledger.audience}") String audience) {
        this.accounts = accounts;
        this.encoder = encoder;
        this.issuer = issuer;
        this.audience = audience;
    }

    @PostMapping(value = "/v1/session/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Token> login(@RequestBody Credentials credentials, HttpServletRequest request) {
        var user = accounts.authenticate(credentials.username(), credentials.password(), request.getRemoteAddr());
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject(user.username())
            .id(user.id()).issuedAt(user.issuedAt()).expiresAt(user.expiresAt()).claim("tenant_id", user.tenant())
            .claim("scope", user.scopes()).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        var jwt = encoder.encode(JwtEncoderParameters.from(header, claims));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Token(jwt.getTokenValue()));
    }

    @PostMapping("/v1/session/logout")
    ResponseEntity<Void> logout(JwtAuthenticationToken jwt) {
        accounts.logout(Identity.from(jwt), jwt.getToken().getId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/v1/session/password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> password(JwtAuthenticationToken jwt, @RequestBody PasswordChange form, HttpServletRequest request) {
        accounts.changePassword(Identity.from(jwt), form.currentPassword(), form.newPassword(), request.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    /** 仅用于本次改密的原密码和新密码。 */
    record PasswordChange(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String currentPassword,
                          @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String newPassword) {
        @Override
        public String toString() {
            return "PasswordChange[redacted]";
        }
    }

    /** 工号和仅供校验的密码。 */
    record Credentials(String username, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    /** 当前登录会话的访问令牌。 */
    record Token(@JsonProperty("access_token") String accessToken) {
        @Override
        public String toString() {
            return "Token[redacted]";
        }
    }
}
