package cn.ledgerlens.observability.middleware;

import cn.ledgerlens.observability.AgentMiddlewareProvider;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.observability.LifecycleLogFormatter;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 合并部署侧和智能体资产的日志开关，为当前运行创建独立的观测中间件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class ObservabilityMiddlewareProvider implements AgentMiddlewareProvider {
    private final BizLogger logs;
    private final LifecycleLogFormatter formatter;
    private final Environment environment;

    public ObservabilityMiddlewareProvider(BizLogger logs, LifecycleLogFormatter formatter, Environment environment) {
        this.logs = logs;
        this.formatter = formatter;
        this.environment = environment;
    }

    @Override
    public List<MiddlewareBase> middlewareFor(String agentName, JsonNode settings) {
        if (!environment.getProperty("ledger.observability.enabled", Boolean.class, true)
            || !settings.path("enabled").asBoolean(true)) {
            return List.of();
        }
        JsonNode events = settings.path("events");
        // 流式回答会重复产生片段事件。每次运行对同一事件只读取一次开关。
        Map<String, Boolean> switches = new ConcurrentHashMap<>();
        Predicate<String> enabled = name -> switches.computeIfAbsent(name, key -> events.path(key).asBoolean(
            environment.getProperty("ledger.observability.events." + key, Boolean.class, !key.endsWith("_CHUNK"))));
        return List.of(new ObservabilityMiddleware(agentName, logs, formatter, enabled));
    }
}
