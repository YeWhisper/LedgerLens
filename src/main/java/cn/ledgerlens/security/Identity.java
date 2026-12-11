package cn.ledgerlens.security;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Set;
import java.util.TreeSet;

/**
 * 从已认证的 JWT 提取租户、用户和权限范围，供业务模块作访问判断。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public record Identity(String tenant, String user, Set<String> scopes) {
    public static Identity from(JwtAuthenticationToken t) {
        var scopes = new TreeSet<String>();
        t.getAuthorities().forEach(a -> {
            if (a.getAuthority().startsWith("SCOPE_")) {
                scopes.add(a.getAuthority().substring(6));
            }
        });
        return new Identity(t.getToken().getClaimAsString("tenant_id"), t.getName(), Set.copyOf(scopes));
    }
}
