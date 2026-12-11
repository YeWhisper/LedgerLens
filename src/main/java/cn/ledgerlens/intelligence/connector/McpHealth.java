package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.ops.asset.AssetRegistry;

import java.util.Map;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 按调用者权限探测已配置的 MCP 工具连接，并向管理端返回可用状态。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
class McpHealth {
    private final AssetRegistry assets;
    private final EnterpriseTools tools;

    McpHealth(AssetRegistry assets, EnterpriseTools tools) {
        this.assets = assets;
        this.tools = tools;
    }

    @GetMapping("/v1/ops/tools/{key}/health")
    Map<String, String> probe(@PathVariable String key, JwtAuthenticationToken auth) {
        String tenant = auth.getToken().getClaimAsString("tenant_id");
        var tool = assets.active(tenant, "TOOL", key, auth.getName())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var scopes = new TreeSet<String>();
        auth.getAuthorities().forEach(a -> {
            if (a.getAuthority().startsWith("SCOPE_")) {
                scopes.add(a.getAuthority().substring(6));
            }
        });
        tools.probe(tool, new IntelligenceService.Caller(tenant, auth.getName(), scopes, "operations"));
        return Map.of("tool", key, "status", "AVAILABLE");
    }
}
