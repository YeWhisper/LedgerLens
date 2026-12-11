package cn.ledgerlens.security.login;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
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
    ResponseEntity<Token> login(@RequestBody Credentials credentials) {
        var user = accounts.authenticate(credentials.username(), credentials.password());
        var now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject(user.username())
            .issuedAt(now).expiresAt(now.plusSeconds(3600)).claim("tenant_id", user.tenant())
            .claim("scope", user.scopes()).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).build();
        var jwt = encoder.encode(JwtEncoderParameters.from(header, claims));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Token(jwt.getTokenValue()));
    }

    record Credentials(String username, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }

    record Token(@JsonProperty("access_token") String accessToken) {
        @Override
        public String toString() {
            return "Token[redacted]";
        }
    }
}
