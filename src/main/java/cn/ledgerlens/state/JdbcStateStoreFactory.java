package cn.ledgerlens.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.state.AgentStateStore;
import org.springframework.stereotype.Component;

/**
 * 每次会话绑定租户，避免把 tenant 塞进模型可见的 RuntimeContext。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class JdbcStateStoreFactory {
    private final AgentStateMapper mapper;
    private final ObjectMapper json;

    public JdbcStateStoreFactory(AgentStateMapper mapper, ObjectMapper json) {
        this.mapper = mapper;
        this.json = json;
    }

    public AgentStateStore forTenant(String tenant) {
        return new JdbcAgentStateStore(mapper, json, tenant);
    }
}
