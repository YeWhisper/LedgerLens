package cn.ledgerlens.testing;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import java.time.Instant;
import java.util.Date;

/**
 * 为 HTTP 集成用例提供登录身份、请求构造和响应解析。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class HttpFixture {
    private HttpFixture() {}

    public static final RSAKey KEY = key();
    public static final String ISSUER = "https://issuer.invalid";
    public static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID("fixture").generate(); }
        catch (JOSEException e) { throw new IllegalStateException(e); }
    }
    public static String env(String k) {
        String value = System.getenv("IT_DB_" + k);
        if (value == null || value.isBlank()) throw new IllegalStateException("Set IT_DB_" + k + " for PostgreSQL integration tests");
        return value;
    }

    public static String bearer(String tenant,String user,String scope) throws Exception {
        return token(tenant,user,scope,"ledgerlens",60,KEY);
    }
    public static String token(String tenant,String user,String scope,String aud,int life,RSAKey key) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject(user).audience(aud)
                .claim("tenant_id",tenant).claim("scope",scope).expirationTime(Date.from(Instant.now().plusSeconds(life))).build();
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),claims);
        token.sign(new RSASSASigner(key));
        return "Bearer " + token.serialize();
    }
}
