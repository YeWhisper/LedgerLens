package cn.ledgerlens.ops.asset;

import cn.ledgerlens.ops.AssetProbe;
import cn.ledgerlens.ops.policy.GatewayRules;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * 保存运营资产版本，按修订号处理发布、灰度和回滚，并记录操作历史。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class AssetService {
    private final AssetMapper mapper;
    private final AssetRegistry registry;
    private final ApplicationEventPublisher events;
    private final ObjectMapper json;
    private final Map<String, AssetProbe> probes;

    AssetService(AssetMapper mapper, AssetRegistry registry, ApplicationEventPublisher events, ObjectMapper json,
        List<AssetProbe> probes) {
        this.mapper = mapper;
        this.registry = registry;
        this.events = events;
        this.json = json;
        Map<String, AssetProbe> byType = new HashMap<>();
        for (var probe : probes) {
            if (byType.put(probe.type(), probe) != null) {
                throw new IllegalStateException("Duplicate probe " + probe.type());
            }
        }
        this.probes = Map.copyOf(byType);
    }

    private static void checkRevision(Asset row, long expected) {
        // 用编辑者看到的修订号识别过期草稿，避免后保存的人覆盖刚发布的配置。
        if (row.revision() != expected) {
            throw new ResponseStatusException(CONFLICT, "STALE_REVISION");
        }
    }

    public List<Asset> list(String tenant) {
        return mapper.assets(tenant);
    }

    public Asset header(String tenant, String type, String key, boolean lock) {
        AssetRules.identity(type, key);
        return mapper.findAsset(tenant, type, key, lock)
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "ASSET_NOT_FOUND"));
    }

    public List<Version> versions(String tenant, String type, String key) {
        return mapper.versions(tenant, type, key).stream()
            .map(row -> new Version(row.version(), registry.parse(row.body()), row.author(), row.created())).toList();
    }

    public List<Release> history(String t, String k, String n) {
        return mapper.releases(t, k, n);
    }

    private JsonNode version(String t, String k, String n, int v) {
        return mapper.version(t, k, n, v).map(registry::parse)
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "VERSION_NOT_FOUND"));
    }

    @Transactional(rollbackFor = Exception.class)
    public Asset save(String tenant, String type, String key, String actor, Save cmd) {
        return write(tenant, type, key, "LOCAL", actor, cmd);
    }

    private Asset write(String tenant, String type, String key, String source, String actor, Save cmd) {
        AssetRules.validate(type, key, cmd.body());
        mapper.ensureAsset(tenant, type, key, source);
        Asset row = header(tenant, type, key, true);
        if (!row.source().equals(source)) {
            throw new ResponseStatusException(CONFLICT, "ASSET_MANAGED_BY_" + row.source());
        }
        checkRevision(row, cmd.expectedRevision());
        int v = row.latest() + 1;
        mapper.saveVersion(tenant, type, key, v, cmd.body().toString(), actor);
        mapper.advanceRevision(v, tenant, type, key);
        return header(tenant, type, key, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public Asset deploy(String tenant, String type, String key, String actor, Deploy cmd) {
        Asset row = header(tenant, type, key, true);
        if (!"LOCAL".equals(row.source())) {
            throw new ResponseStatusException(CONFLICT, "HUB_MANAGED");
        }
        return change(tenant, row, actor, cmd);
    }

    private Asset change(String t, Asset row, String actor, Deploy cmd) {
        checkRevision(row, cmd.expectedRevision());
        String k = row.type(), n = row.key(), action = cmd.action();
        AssetRules.require(cmd.reason() != null && !cmd.reason().isBlank() && cmd.reason().length() <= 300,
            "RELEASE_REASON");
        AssetRules.require(Set.of("PUBLISH", "ROLLBACK", "DISABLE").contains(action == null ? "" : action),
            "RELEASE_ACTION");
        Integer v = cmd.version(), stable = row.stable(), candidate = null;
        int requested = cmd.percent() == null ? 100 : cmd.percent(), pct = 0;
        if (action.equals("DISABLE")) {
            v = null;
            stable = null;
            requested = 0;
        } else {
            AssetRules.require(v != null, "RELEASE_VERSION");
            JsonNode target = version(t, k, n, v);
            // 历史草稿和回滚目标可能早于当前的路由或研究助手参数校验规则。
            if ("INTENT".equals(k) || ("AGENT".equals(k) && "assistant".equals(n))) {
                AssetRules.validate(k, n, target);
            }
            if (action.equals("ROLLBACK")) {
                boolean prior = mapper.fullyReleased(t, k, n, v);
                if (!prior) {
                    throw new ResponseStatusException(CONFLICT, "VERSION_NEVER_FULLY_RELEASED");
                }
                requested = 100;
            }
            AssetRules.require(requested >= 1 && requested <= 100, "ROLLOUT_PERCENT");
            if (requested == 100) {
                stable = v;
            } else {
                if (stable == null || stable.equals(v)) {
                    throw new ResponseStatusException(CONFLICT, "CANARY_REQUIRES_DIFFERENT_BASELINE");
                }
                candidate = v;
                pct = requested;
            }
        }
        mapper.publish(stable, candidate, pct, t, k, n);
        mapper.recordRelease(t, k, n, row.revision() + 1, action, v, requested, actor, cmd.reason());
        // 提交后再发送失效通知，避免订阅者在事务提交前重读旧版本。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                events.publishEvent(new AssetRegistry.Changed(t, k));
            }
        });
        return header(t, k, n, false);
    }

    public Map<String, JsonNode> stableSkills(String tenant) {
        Map<String, JsonNode> result = new TreeMap<>();
        mapper.stableSkills(tenant).forEach(row -> result.put(row.name(), registry.parse(row.body())));
        return result;
    }

    public Trial preview(String t, String kind, String n, String actor, int v, JsonNode input) {
        JsonNode draft = version(t, kind, n, v);
        AssetRules.validate(kind, n, draft);
        AssetProbe probe = probes.get(kind);
        if (probe != null) {
            return new Trial(v, "runtime-preview",
                registry.preview(t, kind, n, draft, () -> probe.preview(t, actor, n, draft, input)));
        }
        if (kind.equals("GATEWAY")) {
            var result =
                GatewayRules.evaluate(draft, input.path("subject").asText(actor), input.path("text").asText(""));
            return new Trial(v, "gateway-policy", json.valueToTree(result));
        }
        // 对模型与远端资产显示配置匹配结果；有副作用的 HTTP / MCP 操作只在显式执行入口发生。
        return new Trial(v, "configuration-inspection", draft);
    }

    @Transactional(rollbackFor = Exception.class)
    public void applyHub(String tenant, Map<String, JsonNode> manifest) {
        AssetRules.require(manifest.size() <= 256, "HUB_SIZE");
        mapper.lockHub(tenant);
        for (var entry : manifest.entrySet()) {
            String key = entry.getKey();
            var body = entry.getValue();
            var current =
                mapper.findAsset(tenant, "SKILL", key, true);
            if (current.isPresent() && !current.get().source().equals("HUB")) {
                throw new ResponseStatusException(CONFLICT, "HUB_NAME_COLLISION");
            }
            if (current.isPresent() && current.get().stable() != null && version(tenant, "SKILL", key,
                current.get().stable()).equals(body)) {
                continue;
            }
            long rev = current.map(Asset::revision).orElse(0L);
            var saved = write(tenant, "SKILL", key, "HUB", "skills-hub", new Save(rev, body));
            change(tenant, saved, "skills-hub",
                new Deploy(saved.revision(), "PUBLISH", saved.latest(), 100, "远程技能目录同步"));
        }
        for (var asset : list(tenant)) {
            if (asset.type().equals("SKILL") && asset.source()
                .equals("HUB") && asset.stable() != null && !manifest.containsKey(asset.key())) {
                change(tenant, asset, "skills-hub", new Deploy(asset.revision(), "DISABLE", null, 0, "远程目录已下线"));
            }
        }
    }

    /**
     * 资产当前的修订号、版本指针和发布状态，供运营端展示与并发编辑。
     */
    public record Asset(String type, String key, String source, long revision, int latest, Integer stable,
                        Integer candidate, int rollout) {
    }

    /**
     * 一份已保存的配置内容，带有版本号、提交人和创建时间。
     */
    public record Version(int version, JsonNode body, String author, Instant created) {
    }

    /**
     * 一次发布操作的审计记录，包含动作、目标版本、比例、人员和原因。
     */
    public record Release(long revision, String action, Integer version, int percent, String actor, String reason,
                          Instant created) {
    }

    /**
     * 提交一份配置草稿，携带编辑开始时看到的资产修订号。
     */
    public record Save(long expectedRevision, JsonNode body) {
    }

    /**
     * 指定发布动作和预期修订号，并保留操作原因供审计。
     */
    public record Deploy(long expectedRevision, String action, Integer version, Integer percent, String reason) {
    }

    /**
     * 返回指定版本在预演模式下的输出，供发布前核对。
     */
    public record Trial(int version, String mode, JsonNode output) {
    }
}
