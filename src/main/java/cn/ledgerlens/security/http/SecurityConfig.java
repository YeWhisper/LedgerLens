package cn.ledgerlens.security.http;

import cn.ledgerlens.security.SessionValidity;
import cn.ledgerlens.security.login.AccountMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.RSAKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 配置 API 的身份验证及访问规则，并按部署模式选择 JWT 验签方式。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Configuration
class SecurityConfig {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9@._:/-]{0,119}");

    /**
     * 配置 API 的身份验证及访问规则，并按部署模式选择 JWT 验签方式。
     */
    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain apiSecurity(HttpSecurity http, @Value("${ledger.starter.enabled:false}") boolean embedded,
        @org.springframework.beans.factory.annotation.Qualifier("ledgerJwtDecoder") JwtDecoder decoder)
        throws Exception {
        if (embedded) {
            http.securityMatcher("/v1/runs/**", "/v1/reviews", "/v1/snapshots/**", "/v1/ops/**", "/v1/flows/**",
                "/v2/runs/**", "/v2/threads/**", "/v2/documents/**", "/v2/messages", "/v2/text", "/v2/peers/**",
                "/v2/a2a/**", "/v2/ag-ui/**", "/.well-known/agent-card.json",
                "/review/config", "/v1/session", "/v1/session/login", "/v1/session/register",
                "/v1/session/logout", "/v1/session/password", "/actuator/prometheus");
        }
        return http.csrf(csrf -> csrf.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)).authorizeHttpRequests(
                a -> a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC,
                        jakarta.servlet.DispatcherType.ERROR).permitAll()
                    .requestMatchers(HttpMethod.GET, "/review/config", "/.well-known/agent-card.json")
                    .permitAll().requestMatchers(HttpMethod.POST, "/v1/session/login", "/v1/session/register").permitAll()
                    .requestMatchers(HttpMethod.POST, "/v1/session/logout", "/v1/session/password").authenticated()
                    // 运营账号也需要读取自己的身份，以进入配置运营页。
                    .requestMatchers(HttpMethod.GET, "/v1/session").hasAnyAuthority("SCOPE_research", "SCOPE_review", "SCOPE_ops")
                    .requestMatchers("/v1/ops/**", "/actuator/prometheus").hasAuthority("SCOPE_ops")
                    .requestMatchers("/v2/**", "/v1/flows/**").hasAuthority("SCOPE_research")
                    .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/metrics", "/actuator/metrics/**")
                    .hasAuthority("SCOPE_ops").requestMatchers(HttpMethod.PUT, "/v1/snapshots/*")
                    .hasAuthority("SCOPE_ingest").requestMatchers(HttpMethod.POST, "/v1/runs")
                    .hasAuthority("SCOPE_research").requestMatchers(HttpMethod.POST, "/v1/runs/*/review")
                    .hasAuthority("SCOPE_review").requestMatchers(HttpMethod.POST, "/v1/runs/*/hitl/**")
                    .hasAuthority("SCOPE_review").requestMatchers(HttpMethod.GET, "/v1/reviews")
                    .hasAuthority("SCOPE_review").requestMatchers(HttpMethod.GET, "/v1/runs/**")
                    .hasAnyAuthority("SCOPE_research", "SCOPE_review").anyRequest().denyAll())
            .oauth2ResourceServer(s -> s.jwt(j -> j.decoder(decoder))).build();
    }

    @Bean(name = "ledgerJwtDecoder")
    @Profile("!demo & !accounts")
    JwtDecoder productionDecoder(@Value("${ledger.jwks}") URI jwks, @Value("${ledger.issuer}") String issuer,
        @Value("${ledger.audience}") String audience) {
        if (!"https".equals(jwks.getScheme()) || jwks.getHost() == null) {
            throw new IllegalArgumentException("JWT_JWKS_URI requires HTTPS");
        }
        return validate(NimbusJwtDecoder.withJwkSetUri(jwks.toString()).build(), issuer, audience);
    }

    @Bean(name = "ledgerJwtDecoder")
    @Profile("demo & !accounts")
    JwtDecoder demoDecoder(@Value("${ledger.demo-public-key}") String der, @Value("${ledger.issuer}") String issuer,
        @Value("${ledger.audience}") String audience) throws Exception {
        var key = (RSAPublicKey) KeyFactory.getInstance("RSA")
            .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(der)));
        return validate(NimbusJwtDecoder.withPublicKey(key).build(), issuer, audience);
    }

    @Bean
    @Profile("accounts")
    SessionValidity accountSessions(AccountMapper accounts) {
        return jwt -> jwt.getId() != null
            && accounts.activeSession(jwt.getId(), jwt.getClaimAsString("tenant_id"), jwt.getSubject());
    }

    @Bean
    @Profile("!accounts")
    SessionValidity externalSessions() {
        // 外部签发的令牌不登记到工作台会话表，继续沿用验签和到期时间限制。
        return jwt -> true;
    }

    @Bean(name = "ledgerJwtDecoder")
    @Profile("accounts")
    JwtDecoder accountDecoder(RSAKey key, SessionValidity sessions, @Value("${ledger.issuer}") String issuer,
        @Value("${ledger.audience}") String audience) throws JOSEException {
        JwtDecoder signed = validate(NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build(), issuer, audience);
        return value -> {
            Jwt jwt = signed.decode(value);
            // 只对通过完整验签的自管令牌查库。撤销、过期、停用和岗位变化均立即生效。
            if (!sessions.active(jwt)) {
                throw new BadJwtException("Invalid session");
            }
            return jwt;
        };
    }

    private JwtDecoder validate(NimbusJwtDecoder decoder, String issuer, String audience) {
        if (issuer.isBlank() || audience.isBlank()) {
            throw new IllegalArgumentException("JWT issuer/audience required");
        }
        OAuth2TokenValidator<Jwt> claims = jwt -> {
            Object tenant = jwt.getClaims().get("tenant_id");
            Object sub = jwt.getClaims().get("sub");
            Object aud = jwt.getClaims().get("aud");
            if (jwt.getExpiresAt() != null && aud instanceof List<?> list && list.contains(
                audience) && tenant instanceof String t && ID.matcher(t)
                .matches() && sub instanceof String s && ID.matcher(s).matches()) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        };
        decoder.setJwtValidator(
            new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), claims));
        return decoder;
    }
}
