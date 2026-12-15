package cn.ledgerlens.security;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 校验助手会话的租户和归属。 */
@Mapper
public interface ThreadMapper {
    boolean owned(@Param("thread") UUID thread, @Param("tenant") String tenant, @Param("owner") String owner);
}
