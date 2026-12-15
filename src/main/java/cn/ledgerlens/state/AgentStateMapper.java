package cn.ledgerlens.state;

import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 模型状态的版本比较、原子写入与会话清理。 */
@Mapper
public interface AgentStateMapper {
    /**
     * 新建版本为 1 的状态，记录已存在时仅允许无版本限制的写入或更新版本为零的记录。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @param key 会话内的状态键
     * @param body 序列化后的状态 JSON
     * @param expected 期望版本，-1 表示不限制版本，0 表示初始化
     * @return 写入后的版本号，版本冲突时为空
     */
    Optional<Long> upsert(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key, @Param("body") String body,
        @Param("expected") long expected);

    /**
     * 仅当当前版本与期望版本一致时替换状态并递增版本号。
     *
     * @param body 序列化后的状态 JSON
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @param key 会话内的状态键
     * @param expected 读取状态时取得的版本号
     * @return 更新后的版本号，记录不存在或版本冲突时为空
     */
    Optional<Long> compareAndSet(@Param("body") String body, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key, @Param("expected") long expected);

    /**
     * 同时读取会话状态及其版本，供后续写入时进行并发校验。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @param key 会话内的状态键
     * @return 状态正文和版本号，状态不存在时为空
     */
    Optional<StateRow> versioned(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key);

    /**
     * 读取会话中指定键的状态正文。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @param key 会话内的状态键
     * @return 序列化后的状态 JSON，状态不存在时为空
     */
    Optional<String> body(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("session") String session, @Param("key") String key);

    /**
     * 检查用户在指定会话中是否保存过状态。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @return 存在至少一条状态记录时为真
     */
    boolean exists(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session);

    /**
     * 删除用户在指定会话内的全部状态。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @return 删除的状态记录数
     */
    int deleteSession(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session);

    /**
     * 删除用户会话内指定键对应的状态。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @param session 会话编号
     * @param key 会话内的状态键
     * @return 删除行数，状态不存在时为零
     */
    int deleteKey(@Param("tenant") String tenant, @Param("owner") String owner, @Param("session") String session,
        @Param("key") String key);

    /**
     * 列出用户仍有状态记录的所有会话。
     *
     * @param tenant 租户标识
     * @param owner 会话所属用户标识
     * @return 去重后的会话编号列表
     */
    List<String> sessions(@Param("tenant") String tenant, @Param("owner") String owner);

    /** 模型会话的序列化状态和并发版本号。 */
    record StateRow(String body, long version) {
    }
}
