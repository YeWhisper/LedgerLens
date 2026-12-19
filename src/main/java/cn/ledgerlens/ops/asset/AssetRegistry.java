package cn.ledgerlens.ops.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

/**
 * 按租户和人员读取生效的运营配置，并在灰度发布时选择该用户对应的版本。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class AssetRegistry {
    private final AssetRegistryMapper mapper;
    private final ObjectMapper json;
    private final AssetCache cache;
    private final ThreadLocal<Overlay> preview = new ThreadLocal<>();

    public AssetRegistry(AssetRegistryMapper mapper, ObjectMapper json,
        @Value("${ledger.ops.local-cache-enabled:${ledger.ops.redis-enabled:false}}") boolean cached) {
        this.mapper = mapper;
        this.json = json;
        this.cache = cached ? new AssetCache() : null;
    }

    /**
     * 返回范围 0..99 的哈希值，用于灰度发布。
     * @param tenant
     * @param type
     * @param key
     * @param user
     * @return
     */
    static int bucket(String tenant, String type, String key, String user) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                .digest(String.join("\0", tenant, type, key, user).getBytes(StandardCharsets.UTF_8));
            return ((d[0] & 255) * 256 + (d[1] & 255)) % 100;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 按名称定位单项配置。试跑草稿只对当前线程生效，不能写入租户共享缓存。
     *
     * @param tenant 租户标识
     * @param type 资产类型
     * @param key 资产名称
     * @param subject 用于灰度分桶的用户标识
     * @return 独立的配置副本，未发布或已下线时为空
     */
    public Optional<JsonNode> active(String tenant, String type, String key, String subject) {
        // 先检查试跑草稿
        Overlay override = overlay(tenant, type);
        if (override != null && override.name().equals(key)) {
            return Optional.of(override.body().deepCopy());
        }
        if (cache == null) {
            AssetRegistryMapper.PublishedRow row = mapper.publishedOne(tenant, type, key);
            if (row == null) {
                return Optional.empty();
            }
            // 直查只解析命中的版本。新建的 JSON 树不与其他请求共享，无需再复制。
            // 是否是灰度发布
            boolean canary = row.candidateBody() != null && inRollout(tenant, type, key, subject, row.rollout());
            return Optional.ofNullable(parse(canary ? row.candidateBody() : row.stableBody()));
        }
        Entry entry = load(tenant, type).entries().get(key);
        return entry == null ? Optional.empty() : Optional.ofNullable(select(tenant, type, subject, entry));
    }

    /**
     * 按租户和人员读取生效的运营配置，并在灰度发布时选择该用户对应的版本。
     *
     * @param tenant 租户标识
     * @param type 资产类型
     * @param subject 用于灰度分桶的用户标识
     * @return 以资产名称索引的只读集合，正文与缓存隔离
     */
    public Map<String, JsonNode> active(String tenant, String type, String subject) {
        var values = new LinkedHashMap<String, JsonNode>();
        for (var e : load(tenant, type).entries().values()) {
            JsonNode node = select(tenant, type, subject, e);
            if (node != null) {
                values.put(e.name(), node);
            }
        }
        Overlay override = overlay(tenant, type);
        if (override != null) {
            values.put(override.name(), override.body().deepCopy());
        }
        return Collections.unmodifiableMap(values);
    }

    /** 每次按当前用户选版本，只复制最终返回的正文，防止调用方修改共享的 JSON 树。 */
    private JsonNode select(String tenant, String type, String subject, Entry entry) {
        boolean canary = entry.candidate() != null && inRollout(tenant, type, entry.name(), subject, entry.rollout());
        JsonNode selected = canary ? entry.candidate() : entry.stable();
        return selected == null || cache == null ? selected : selected.deepCopy();
    }

    private static boolean inRollout(String tenant, String type, String name, String subject, int rollout) {
        return bucket(tenant, type, name, subject) < rollout;
    }

    private Overlay overlay(String tenant, String type) {
        Overlay current = preview.get();
        return current != null && current.tenant().equals(tenant) && current.type().equals(type) ? current : null;
    }

    /** 制度取证直读发布指针和对应版本，避免缓存切换时把旧正文标记为新版本。 */
    public List<PolicyVersion> policies(String tenant, String user, String previousRef, String currentRef) {
        return mapper.policies(tenant, previousRef, currentRef).stream().map(row -> {
            boolean candidate = inRollout(tenant, "KNOWLEDGE", row.name(), user, row.rollout());
            Integer version = candidate ? row.candidate() : row.stable();
            return new PolicyVersion(row.name(), version == null ? 0 : version,
                parse(candidate ? row.candidateBody() : row.stableBody()));
        })
            .filter(v -> v.body() != null && "LOCAL".equals(v.body().path("provider").asText())).toList();
    }

    /**
     * 实际命中的租户知识源及其不可变版本号。
     *
     * @param name 知识源名称
     * @param version 本次取证采用的版本号
     * @param body 与版本号在同一次查询中读取的制度配置
     */
    public record PolicyVersion(String name, int version, JsonNode body) {
    }

    /** 已明确下线的同名内置资产须保持下线。草稿和未进首发灰度的用户继续使用发布前的行为。 */
    public Set<String> disabled(String tenant, String kind) {
        return cache == null ? Set.copyOf(mapper.disabledNames(tenant, kind)) : load(tenant, kind).disabled();
    }

    /** 仅作用于本次预演调用线程，finally 确保同线程处理下一租户前已复原。 */
    <T> T preview(String tenant, String type, String key, JsonNode body, Supplier<T> operation) {
        var previous = preview.get();
        preview.set(new Overlay(tenant, type, key, body));
        try {
            return operation.get();
        } finally {
            if (previous == null) {
                preview.remove();
            } else {
                preview.set(previous);
            }
        }
    }

    private Batch load(String tenant, String kind) {
        return cache == null ? query(tenant, kind) : cache.get(tenant, kind, () -> query(tenant, kind));
    }

    /** 发布事务提交后，本地事件与其他实例发送的 Redis 通知共用此入口。 */
    @EventListener
    public void invalidate(Changed event) {
        if (cache != null) {
            cache.invalidate(event.tenant(), event.type());
        }
    }

    /**
     * 按租户和类型一次构建名称索引及下线清单，保留数据库返回的名称顺序。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @return 同一次查询得到的稳定版、候选版及下线状态
     */
    private Batch query(String tenant, String kind) {
        long began = System.nanoTime();
        var entries = new LinkedHashMap<String, Entry>();
        var disabled = new HashSet<String>();
        // 统计名称和 JSON 内容的字符数
        long characters = 0;
        for (var row : mapper.published(tenant, kind)) {
            if (row.stableBody() == null && row.candidateBody() == null) {
                disabled.add(row.name());
            } else {
                entries.put(row.name(), entry(row));
            }
            characters += row.name().length();
            characters += row.stableBody() == null ? 0 : row.stableBody().length();
            characters += row.candidateBody() == null ? 0 : row.candidateBody().length();
        }
        return new Batch(began, Collections.unmodifiableMap(entries), Set.copyOf(disabled), characters);
    }

    private Entry entry(AssetRegistryMapper.PublishedRow row) {
        return new Entry(row.name(), parse(row.stableBody()), parse(row.candidateBody()), row.rollout());
    }

    JsonNode parse(String s) {
        if (s == null) {
            return null;
        }
        try {
            return json.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored configuration", e);
        }
    }

    /**
     * 标识已变更的租户和资产类型，供本地及跨实例缓存失效。
     *
     * @param tenant 发布配置的租户标识
     * @param type 本次发布涉及的资产类型
     */
    public record Changed(String tenant, String type) {
    }

    /**
     * 一项配置的稳定版本、候选版本和灰度比例，供按用户分流。
     * @param name 配置名称
     * @param stable 稳定版本
     * @param candidate 候选版本
     * @param rollout 灰度比例
     */
    record Entry(String name, JsonNode stable, JsonNode candidate, int rollout) {
    }

    /**
     * 同一租户和类型的完整配置快照。
     *
     * @param loaded 数据库查询开始时的单调时钟读数，单位为纳秒
     * @param entries 按名称索引的配置，保留稳定版和灰度候选版
     * @param disabled 已下线的资产名称
     * @param characters 名称和两版 JSON 的字符总数，用于估算缓存权重
     */
    record Batch(long loaded, Map<String, Entry> entries, Set<String> disabled, long characters) {
    }

    /**
     * 仅在草稿预演期间临时覆盖指定租户的一项配置。
     *
     * @param tenant 试跑所属租户
     * @param type 试跑的资产类型
     * @param name 被临时覆盖的资产名称
     * @param body 仅供本次试跑读取的配置正文
     */
    private record Overlay(String tenant, String type, String name, JsonNode body) {
    }
}
