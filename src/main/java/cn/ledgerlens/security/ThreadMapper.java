package cn.ledgerlens.security;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 校验助手会话的租户和归属。 */
@Mapper
public interface ThreadMapper {
    /**
     * 核验助手会话是否属于指定租户下的用户。
     *
     * @param thread 助手会话编号
     * @param tenant 租户标识
     * @param owner 待核验的用户标识
     * @return 会话存在且租户和用户均匹配时为真
     */
    boolean owned(@Param("thread") UUID thread, @Param("tenant") String tenant, @Param("owner") String owner);
}
