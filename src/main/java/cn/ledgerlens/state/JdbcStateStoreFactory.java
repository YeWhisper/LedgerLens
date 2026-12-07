package cn.ledgerlens.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.state.AgentStateStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 每次会话绑定租户，避免把 tenant 塞进模型可见的 RuntimeContext。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class JdbcStateStoreFactory {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public JdbcStateStoreFactory(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public AgentStateStore forTenant(String tenant) {
        return new JdbcAgentStateStore(db, json, tenant);
    }
}
