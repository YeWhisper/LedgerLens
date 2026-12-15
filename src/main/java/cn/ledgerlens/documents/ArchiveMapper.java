package cn.ledgerlens.documents;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 文档归档任务与对象摘要核对。 */
@Mapper
public interface ArchiveMapper {
    int enqueue(@Param("id") UUID id, @Param("bytes") byte[] bytes);

    Copy claim();

    int stored(@Param("id") UUID id, @Param("attempt") int attempt);

    int retry(@Param("delay") long delay, @Param("id") UUID id, @Param("attempt") int attempt);

    ArchiveRow find(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /** 后台本次领取的原件副本，携带上传重试次数。 */
    record Copy(UUID id, byte[] bytes, int attempt) {
    }

    /** 归档进度与上传时的内容摘要。 */
    record ArchiveRow(String state, String digest) {
    }
}
