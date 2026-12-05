package cn.ledgerlens.security;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Set;
import java.util.TreeSet;

public record Identity(String tenant, String user, Set<String> scopes) {
    public static Identity from(JwtAuthenticationToken t) {
        var scopes = new TreeSet<String>();
        t.getAuthorities().forEach(a -> {
            if (a.getAuthority().startsWith("SCOPE_"))
                scopes.add(a.getAuthority().substring(6));
        });
        return new Identity(t.getToken().getClaimAsString("tenant_id"), t.getName(), Set.copyOf(scopes));
    }
}
