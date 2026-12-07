package cn.ledgerlens.observability.hook;

import cn.ledgerlens.observability.AgentHookProvider;
import cn.ledgerlens.observability.BizLogger;
import cn.ledgerlens.observability.HookLogFormatter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import io.agentscope.core.hook.Hook;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 全局总开关、事件默认值、Agent 资产中的逐事件覆盖。每次执行单独分配计时器。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class ObservabilityAgentHookProvider implements AgentHookProvider {
    private final BizLogger logs;
    private final HookLogFormatter formatter;
    private final Environment env;

    public ObservabilityAgentHookProvider(BizLogger logs, HookLogFormatter formatter, Environment env) {
        this.logs = logs;
        this.formatter = formatter;
        this.env = env;
    }

    public List<Hook> hooksFor(String agent) {
        return hooksFor(agent, MissingNode.getInstance());
    }

    @Override
    public List<Hook> hooksFor(String agent, JsonNode config) {
        if (!env.getProperty("ledger.observability.enabled", Boolean.class, true) || !config.path("enabled")
            .asBoolean(true))
            return List.of();
        return List.of(new ObservabilityHook(logs, formatter, name -> config.path("events").path(name).asBoolean(
            env.getProperty("ledger.observability.events." + name, Boolean.class, !name.endsWith("_CHUNK")))));
    }
}
