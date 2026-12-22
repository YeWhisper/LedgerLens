package cn.ledgerlens.intelligence.connector;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.observability.FailureLog;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 机构可在 JWT 和 Agent/Skill 作用域之外加一层人员授权。决定只在相同租户、人员、角色和 Agent 间复用。
 *  用户权益
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class UserEntitlements {
    private final Map<Key, Entry> cache = new LinkedHashMap<>(32, .75f, true);
    private final TrustedConnections trusted;
    private final String connection, path;
    private final boolean open;
    private final MeterRegistry meters;

    UserEntitlements(TrustedConnections trusted, MeterRegistry meters,
        @Value("${ledger.access.connection:}") String connection,
        @Value("${ledger.access.path:/authorize}") String path,
        @Value("${ledger.access.failure:CLOSED}") String failure) {
        if (!Set.of("OPEN", "CLOSED").contains(failure)) {
            throw new IllegalArgumentException("Invalid entitlement fallback");
        }
        this.trusted = trusted;
        this.meters = meters;
        this.connection = connection;
        this.path = path;
        this.open = "OPEN".equals(failure);
    }

    public void check(String tenant, String user, Set<String> scopes, String agent) {
        if (connection.isBlank()) {
            return;
        }
        IntelligenceService.Caller caller = new IntelligenceService.Caller(tenant, user, scopes, "gateway");
        Key key = new Key(caller, agent);
        long now = System.nanoTime();
        Entry found;
        synchronized (cache) {
            found = cache.get(key);
        }
        // 缓存存在时间小于2秒
        if (found != null && now - found.at() < TimeUnit.SECONDS.toNanos(2)) {
            // 缓存命中加一
            count("cache");
            if (!found.allowed()) {
                throw Data.denied();
            }
            return;
        }
        // 尝试从授权服务获取结果
        boolean allowed;
        try {
            var answer =
                trusted.send(connection, path, caller, "POST", Map.of("agent", agent), Map.of(), Duration.ofSeconds(2))
                    .json().get("allowed");
            if (answer == null || !answer.isBoolean()) {
                throw Data.denied();
            }
            allowed = answer.asBoolean();
        } catch (ResponseStatusException e) {
            String reason = Objects.toString(e.getReason(), "");
            boolean outage = reason.equals("CONNECTOR_UNAVAILABLE") || reason.matches("CONNECTOR_HTTP_5[0-9][0-9]");
            // 仅在授权服务故障且调用人只有 research 权限时允许降级，明确拒绝的请求仍须拒绝。
            if (!outage || !open || !Set.of("research").equals(scopes)) {
                throw e;
            }
            FailureLog.warn(UserEntitlements.class, e, "Entitlement service unavailable, using configured read-only fallback");
            count("open_on_outage");
            return;
        }
        synchronized (cache) {
            cache.put(key, new Entry(now, allowed));
            if (cache.size() > 1024) {
                var eldest = cache.keySet().iterator();
                eldest.next();
                eldest.remove();
            }
        }
        count(allowed ? "allow" : "deny");
        if (!allowed) {
            throw Data.denied();
        }
    }

    private void count(String value) {
        meters.counter("ledgerlens.entitlement", "result", value).increment();
    }

    /**
     * 以调用人完整身份和目标智能体为键，隔离人员授权缓存。
     */
    private record Key(IntelligenceService.Caller who, String agent) {
    }

    /**
     * 保存授权结果与获取时间，供缓存读取时判断是否过期。
     */
    private record Entry(long at, boolean allowed) {
    }
}
