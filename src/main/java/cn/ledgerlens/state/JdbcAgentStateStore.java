package cn.ledgerlens.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * 在 PostgreSQL 中保存 AgentScope 会话状态并支持按预期版本写入。
 * 每个实例绑定一个受信租户。比较、写入和返回新版本在同一条 SQL 中，跨实例依然原子。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
final class JdbcAgentStateStore implements AgentStateStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String tenant;

    JdbcAgentStateStore(JdbcTemplate db, ObjectMapper json, String tenant) {
        this.db = db;
        this.json = json;
        this.tenant = tenant;
    }

    @Override
    public boolean supportsVersioning() {
        return true;
    }

    @Override
    public void save(String user, String session, String key, State state) {
        saveIfVersion(user, session, key, state, UNVERSIONED);
    }

    @Override
    public void save(String user, String session, String key, List<? extends State> states) {
        write(user, session, key, JsonUtils.getJsonCodec().toJson(states), UNVERSIONED);
    }

    @Override
    public long saveIfVersion(String user, String session, String key, State state, long expected) {
        return write(user, session, key, JsonUtils.getJsonCodec().toJson(state), expected);
    }

    private long write(String user, String session, String key, String body, long expected) {
        String owner = Objects.toString(user, "");
        List<Long> result;
        if (expected == 0 || expected == UNVERSIONED) {
            result = db.queryForList("""
                INSERT INTO agent_state(tenant,user_id,session_id,state_key,body,version)
                VALUES(?,?,?,?,?::jsonb,1) ON CONFLICT(tenant,user_id,session_id,state_key)
                DO UPDATE SET body=excluded.body,version=agent_state.version+1,updated_at=now()
                WHERE ?=-1 OR agent_state.version=0 RETURNING version
                """, Long.class, tenant, owner, session, key, body, expected);
        } else {
            result = db.queryForList("""
                UPDATE agent_state SET body=?::jsonb,version=version+1,updated_at=now()
                WHERE tenant=? AND user_id=? AND session_id=? AND state_key=? AND version=?
                RETURNING version
                """, Long.class, body, tenant, owner, session, key, expected);
        }
        return result.stream().findFirst().orElse(UNVERSIONED);
    }

    @Override
    public <T extends State> Optional<T> get(String user, String session, String key, Class<T> type) {
        return Optional.ofNullable(getVersioned(user, session, key, type).value());
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(String user, String session, String key, Class<T> type) {
        return db.query("""
                    SELECT body,version FROM agent_state WHERE tenant=? AND user_id=? AND session_id=? AND state_key=?
                    """,
                (rs, n) -> new VersionedState<>(JsonUtils.getJsonCodec().fromJson(rs.getString(1), type), rs.getLong(2)),
                tenant, Objects.toString(user, ""), session, key).stream().findFirst()
            .orElse(new VersionedState<>(null, 0));
    }

    @Override
    public <T extends State> List<T> getList(String user, String session, String key, Class<T> type) {
        var bodies = db.queryForList("""
            SELECT body::text FROM agent_state WHERE tenant=? AND user_id=? AND session_id=? AND state_key=?
            """, String.class, tenant, Objects.toString(user, ""), session, key);
        if (bodies.isEmpty()) {
            return List.of();
        }
        try {
            var values = new ArrayList<T>();
            for (var item : json.readTree(bodies.get(0))) {
                values.add(JsonUtils.getJsonCodec().fromJson(item.toString(), type));
            }
            return List.copyOf(values);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Invalid stored SDK state", e);
        }
    }

    @Override
    public boolean exists(String user, String session) {
        return Boolean.TRUE.equals(
            db.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_state WHERE tenant=? AND user_id=? AND session_id=?)",
                Boolean.class, tenant, Objects.toString(user, ""), session));
    }

    @Override
    public void delete(String user, String session) {
        db.update("DELETE FROM agent_state WHERE tenant=? AND user_id=? AND session_id=?", tenant,
            Objects.toString(user, ""), session);
    }

    @Override
    public void delete(String user, String session, String key) {
        db.update("DELETE FROM agent_state WHERE tenant=? AND user_id=? AND session_id=? AND state_key=?", tenant,
            Objects.toString(user, ""), session, key);
    }

    @Override
    public Set<String> listSessionIds(String user) {
        return Set.copyOf(
            db.queryForList("SELECT DISTINCT session_id FROM agent_state WHERE tenant=? AND user_id=?", String.class,
                tenant, Objects.toString(user, "")));
    }
}
