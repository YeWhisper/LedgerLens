package cn.ledgerlens.research;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 按租户保存不可变估值快照。 */
@Mapper
public interface SnapshotMapper {
    int insertIfAbsent(@Param("tenant") String tenant, @Param("id") UUID id, @Param("body") String body,
        @Param("owner") String owner);

    Boolean matches(@Param("body") String body, @Param("tenant") String tenant, @Param("id") UUID id);

    Optional<String> payload(@Param("tenant") String tenant, @Param("id") UUID id);
}
