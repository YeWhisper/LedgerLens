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
import java.util.concurrent.TimeUnit;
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
    private final boolean cached;
    private final ThreadLocal<Overlay> preview = new ThreadLocal<>();
    private final Map<Key, Batch> cache = new LinkedHashMap<>(32, 0.75f, true);

    public AssetRegistry(AssetRegistryMapper mapper, ObjectMapper json,
        @Value("${ledger.ops.redis-enabled:false}") boolean cached) {
        this.mapper = mapper;
        this.json = json;
        this.cached = cached;
    }

    static int bucket(String tenant, String type, String key, String user) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                .digest(String.join("\0", tenant, type, key, user).getBytes(StandardCharsets.UTF_8));
            return ((d[0] & 255) * 256 + (d[1] & 255)) % 100;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<JsonNode> active(String tenant, String type, String key, String subject) {
        return Optional.ofNullable(active(tenant, type, subject).get(key));
    }

    public Map<String, JsonNode> active(String tenant, String type, String subject) {
        var values = new LinkedHashMap<String, JsonNode>();
        for (var e : load(tenant, type)) {
            var node = e.candidate() != null && bucket(tenant, type, e.name(), subject) < e.rollout() ? e.candidate()
                : e.stable();
            if (node != null) {
                values.put(e.name(), node.deepCopy());
            }
        }
        var override = preview.get();
        if (override != null && override.tenant().equals(tenant) && override.type().equals(type)) {
            values.put(override.name(), override.body().deepCopy());
        }
        return Collections.unmodifiableMap(values);
    }

    /** 制度取证直读发布指针和对应版本，避免缓存切换时把旧正文标记为新版本。 */
    public List<PolicyVersion> policies(String tenant, String user, String previousRef, String currentRef) {
        return mapper.policies(tenant, previousRef, currentRef).stream().map(row -> {
            boolean candidate = bucket(tenant, "KNOWLEDGE", row.name(), user) < row.rollout();
            Integer version = candidate ? row.candidate() : row.stable();
            return new PolicyVersion(row.name(), version == null ? 0 : version,
                parse(candidate ? row.candidateBody() : row.stableBody()));
        })
            .filter(v -> v.body() != null && "LOCAL".equals(v.body().path("provider").asText())).toList();
    }

    /** 实际命中的租户知识源及其不可变版本号。 */
    public record PolicyVersion(String name, int version, JsonNode body) {
    }

    /** 已明确下线的同名内置资产须保持下线。草稿和未进首发灰度的用户继续使用发布前的行为。 */
    public Set<String> disabled(String tenant, String kind) {
        var names = new HashSet<String>();
        List<Entry> load = load(tenant, kind);
        for (var entry : load) {
            if (entry.stable() == null && entry.candidate() == null) {
                names.add(entry.name());
            }
        }
        return Set.copyOf(names);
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

    private List<Entry> load(String tenant, String kind) {
        if (!cached) {
            return query(tenant, kind);
        }
        var key = new Key(tenant, kind);
        synchronized (cache) {
            var batch = cache.get(key);
            if (batch != null && System.nanoTime() - batch.loaded() < TimeUnit.SECONDS.toNanos(2)) {
                return batch.entries();
            }
        }
        // Pub/Sub 失联或刷新与读取竞争时，旧配置最多保留两个秒级刷新窗口内的一次剩余 TTL。
        long began = System.nanoTime();
        var rows = query(tenant, kind);
        synchronized (cache) {
            var newer = cache.get(key);
            if (newer != null && newer.loaded() > began) {
                return newer.entries();
            }
            if (cache.size() >= 256) {
                var eldest = cache.keySet().iterator();
                eldest.next();
                eldest.remove();
            }
            cache.put(key, new Batch(began, rows));
        }
        return rows;
    }

    @EventListener
    public void invalidate(Changed event) {
        synchronized (cache) {
            cache.remove(new Key(event.tenant(), event.type()));
        }
    }

    private List<Entry> query(String tenant, String kind) {
        return mapper.published(tenant, kind).stream()
            .map(row -> new Entry(row.name(), parse(row.stableBody()), parse(row.candidateBody()), row.rollout()))
            .toList();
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
     */
    public record Changed(String tenant, String type) {
    }

    /**
     * 按租户和资产类型隔离一批可缓存的配置。
     */
    private record Key(String tenant, String type) {
    }

    /**
     * 一项配置的稳定版本、候选版本和灰度比例，供按用户分流。
     */
    private record Entry(String name, JsonNode stable, JsonNode candidate, int rollout) {
    }

    /**
     * 缓存同一租户和类型的配置列表及装载时间。
     */
    private record Batch(long loaded, List<Entry> entries) {
    }

    /**
     * 仅在草稿预演期间临时覆盖指定租户的一项配置。
     */
    private record Overlay(String tenant, String type, String name, JsonNode body) {
    }
}
