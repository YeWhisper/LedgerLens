package cn.ledgerlens.documents;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 文档归档任务与对象摘要核对。 */
@Mapper
public interface ArchiveMapper {
    /**
     * 保存文档原始内容并创建待上传的归档任务。
     *
     * @param id 文档编号
     * @param bytes 文档原始字节
     * @return 新增的归档任务数
     */
    int enqueue(@Param("id") UUID id, @Param("bytes") byte[] bytes);

    /**
     * 跳过已锁定的任务，领取最早可上传的文档并递增尝试序号。
     *
     * @return 文档编号、原始内容和本次尝试序号，无可用任务时返回 {@code null}
     */
    Copy claim();

    /**
     * 仅在尝试序号匹配且仍在上传时标记归档成功并清空暂存的原始内容。
     *
     * @param id 文档编号
     * @param attempt 领取归档任务时返回的尝试序号
     * @return 更新行数，为零表示上传状态或尝试序号已变化
     */
    int stored(@Param("id") UUID id, @Param("attempt") int attempt);

    /**
     * 将匹配本次尝试序号的归档任务重新排队并推迟下次上传时间。
     *
     * @param delay 重试等待秒数
     * @param id 文档编号
     * @param attempt 领取归档任务时返回的尝试序号
     * @return 更新行数，尝试序号已变化时为零
     */
    int retry(@Param("delay") long delay, @Param("id") UUID id, @Param("attempt") int attempt);

    /**
     * 按租户和文档归属查询归档状态及原文摘要。
     *
     * @param id 文档编号
     * @param tenant 租户标识
     * @param owner 所属用户标识
     * @return 归档状态和内容摘要，未找到可见记录时返回 {@code null}
     */
    ArchiveRow find(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    /** 后台本次领取的原件副本，携带上传重试次数。 */
    record Copy(UUID id, byte[] bytes, int attempt) {
    }

    /** 归档进度与上传时的内容摘要。 */
    record ArchiveRow(String state, String digest) {
    }
}
