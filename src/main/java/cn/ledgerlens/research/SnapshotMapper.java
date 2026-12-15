package cn.ledgerlens.research;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 按租户保存不可变估值快照。 */
@Mapper
public interface SnapshotMapper {
    /**
     * 按租户和快照编号插入估值数据，保留同编号的已有快照。
     *
     * @param tenant 租户标识
     * @param id 估值快照编号
     * @param body 估值快照的 JSON 正文
     * @param owner 快照导入人标识
     * @return 新增行数，快照已存在时为零
     */
    int insertIfAbsent(@Param("tenant") String tenant, @Param("id") UUID id, @Param("body") String body,
        @Param("owner") String owner);

    /**
     * 按数据库的 JSONB 相等规则比对快照内容。
     *
     * @param body 估值快照的 JSON 正文
     * @param tenant 租户标识
     * @param id 估值快照编号
     * @return 内容是否一致，快照不存在时返回 {@code null}
     */
    Boolean matches(@Param("body") String body, @Param("tenant") String tenant, @Param("id") UUID id);

    /**
     * 读取指定租户的估值快照正文。
     *
     * @param tenant 租户标识
     * @param id 估值快照编号
     * @return 快照的 JSON 正文，未找到时为空
     */
    Optional<String> payload(@Param("tenant") String tenant, @Param("id") UUID id);
}
