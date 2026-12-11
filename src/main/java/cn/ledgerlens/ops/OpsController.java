package cn.ledgerlens.ops;

import cn.ledgerlens.ops.asset.AssetService;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 提供资产编辑、版本查询、试跑、发布以及稳定技能目录的 HTTP 接口。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v1/ops")
class OpsController {
    private final AssetService assets;
    private final ObjectMapper json;

    OpsController(AssetService assets, ObjectMapper json) {
        this.assets = assets;
        this.json = json;
    }

    private static String tenant(JwtAuthenticationToken jwt) {
        return jwt.getToken().getClaimAsString("tenant_id");
    }

    @GetMapping("/assets")
    List<AssetService.Asset> index(JwtAuthenticationToken jwt) {
        return assets.list(tenant(jwt));
    }

    @GetMapping("/assets/{kind}/{key}")
    Map<String, Object> detail(JwtAuthenticationToken jwt, @PathVariable String kind, @PathVariable String key) {
        String t = tenant(jwt);
        return Map.of("asset", assets.header(t, kind, key, false), "versions", assets.versions(t, kind, key),
            "releases", assets.history(t, kind, key));
    }

    @PostMapping("/assets/{kind}/{key}/versions")
    AssetService.Asset save(JwtAuthenticationToken jwt, @PathVariable String kind, @PathVariable String key,
        @RequestBody AssetService.Save cmd) {
        return assets.save(tenant(jwt), kind, key, jwt.getName(), cmd);
    }

    @PostMapping("/assets/{kind}/{key}/releases")
    AssetService.Asset deploy(JwtAuthenticationToken jwt, @PathVariable String kind, @PathVariable String key,
        @RequestBody AssetService.Deploy cmd) {
        return assets.deploy(tenant(jwt), kind, key, jwt.getName(), cmd);
    }

    @PostMapping("/assets/{kind}/{key}/preview")
    Map<String, Object> preview(JwtAuthenticationToken jwt, @PathVariable String kind, @PathVariable String key,
        @RequestBody Compare cmd) {
        String t = tenant(jwt);
        var input = cmd.input() == null ? json.createObjectNode() : cmd.input();
        var draft = assets.preview(t, kind, key, jwt.getName(), cmd.version(), input);
        if (cmd.baseline() == null) {
            return Map.of("selected", draft);
        }
        var before = assets.preview(t, kind, key, jwt.getName(), cmd.baseline(), input);
        return Map.of("selected", draft, "baseline", before, "changed", !draft.output().equals(before.output()));
    }

    @GetMapping("/skills-hub")
    ResponseEntity<?> hub(JwtAuthenticationToken jwt,
        @RequestHeader(value = "If-None-Match", required = false) String match) throws Exception {
        String t = tenant(jwt);
        // 快照只导出已全量发布的内容。灰度版本继续由发布方按用户分桶，不扩散到所有下游。
        Map<String, JsonNode> all = assets.stableSkills(t);
        var value = json.createObjectNode().put("tenant", t).set("skills", json.valueToTree(all));
        byte[] bytes = json.writeValueAsBytes(value);
        String tag =
            "\"" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)) + "\"";
        if (tag.equals(match)) {
            return ResponseEntity.status(304).eTag(tag).build();
        }
        return ResponseEntity.ok().eTag(tag).contentType(MediaType.APPLICATION_JSON)
            .body(new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * 指定试跑版本、可选基线和样例输入，供比较配置变更前后的输出。
     */
    record Compare(int version, Integer baseline, JsonNode input) {
    }
}
