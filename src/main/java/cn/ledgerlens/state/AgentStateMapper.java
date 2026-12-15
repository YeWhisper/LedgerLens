package cn.ledgerlens.state;

import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 模型状态的版本比较、原子写入与会话清理。 */
@Mapper
public interface AgentStateMapper {
    Optional<Long> upsert(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key, @Param("body") String body,
        @Param("expected") long expected);

    Optional<Long> compareAndSet(@Param("body") String body, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key, @Param("expected") long expected);

    Optional<StateRow> versioned(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key);

    Optional<String> body(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key);

    boolean exists(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session);

    int deleteSession(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session);

    int deleteKey(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session,
        @Param("key") String key);

    List<String> sessions(@Param("tenant") String tenant, @Param("owner") String owner);

    /** 模型会话的序列化状态和并发版本号。 */
    record StateRow(String body, long version) {
    }
}
