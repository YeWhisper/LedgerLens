package cn.ledgerlens.documents;

import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 文档入库与用户可见的引用片段。 */
@Mapper
public interface DocumentMapper {
    /**
     * 保存文档归属、内容摘要、解析片段和元数据。
     *
     * @param id 文档编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @param name 文件名
     * @param mime 文档的媒体类型
     * @param digest 原始文档的内容摘要
     * @param chunks 解析后的文本片段 JSON 数组
     * @param metadata 文档元数据 JSON
     * @return 新增的文档行数
     */
    int save(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("name") String name, @Param("mime") String mime, @Param("digest") String digest,
        @Param("chunks") String chunks, @Param("metadata") String metadata);

    /**
     * 按租户和文档归属读取已解析的文本片段。
     *
     * @param id 文档编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @return 文本片段的 JSON 数组，未找到可见文档时为空
     */
    Optional<String> chunks(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);
}
