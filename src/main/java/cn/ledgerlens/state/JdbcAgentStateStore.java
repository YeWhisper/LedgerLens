package cn.ledgerlens.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;

import java.util.*;

/**
 * 在 PostgreSQL 中保存 AgentScope 会话状态并支持按预期版本写入。
 * 每个实例绑定一个受信租户。比较、写入和返回新版本在同一条 SQL 中，跨实例依然原子。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
final class JdbcAgentStateStore implements AgentStateStore {
    private final AgentStateMapper mapper;
    private final ObjectMapper json;
    private final String tenant;

    JdbcAgentStateStore(AgentStateMapper mapper, ObjectMapper json, String tenant) {
        this.mapper = mapper;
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
        Optional<Long> result;
        if (expected == 0 || expected == UNVERSIONED) {
            result = mapper.upsert(tenant, owner, session, key, body, expected);
        } else {
            result = mapper.compareAndSet(body, tenant, owner, session, key, expected);
        }
        return result.orElse(UNVERSIONED);
    }

    @Override
    public <T extends State> Optional<T> get(String user, String session, String key, Class<T> type) {
        return Optional.ofNullable(getVersioned(user, session, key, type).value());
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(String user, String session, String key, Class<T> type) {
        return mapper.versioned(tenant, Objects.toString(user, ""), session, key)
            .map(row -> new VersionedState<>(JsonUtils.getJsonCodec().fromJson(row.body(), type), row.version()))
            .orElse(new VersionedState<>(null, 0));
    }

    @Override
    public <T extends State> List<T> getList(String user, String session, String key, Class<T> type) {
        var body = mapper.body(tenant, Objects.toString(user, ""), session, key);
        if (body.isEmpty()) {
            return List.of();
        }
        try {
            var values = new ArrayList<T>();
            for (var item : json.readTree(body.get())) {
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
            mapper.exists(tenant, Objects.toString(user, ""), session));
    }

    @Override
    public void delete(String user, String session) {
        mapper.deleteSession(tenant, Objects.toString(user, ""), session);
    }

    @Override
    public void delete(String user, String session, String key) {
        mapper.deleteKey(tenant, Objects.toString(user, ""), session, key);
    }

    @Override
    public Set<String> listSessionIds(String user) {
        return Set.copyOf(
            mapper.sessions(tenant, Objects.toString(user, "")));
    }
}
