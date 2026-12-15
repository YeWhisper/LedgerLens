package cn.ledgerlens.documents;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 文档入库与用户可见的引用片段。 */
@Mapper
public interface DocumentMapper {
    int save(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("name") String name, @Param("mime") String mime, @Param("digest") String digest,
        @Param("chunks") String chunks, @Param("metadata") String metadata);

    Optional<String> chunks(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);
}
