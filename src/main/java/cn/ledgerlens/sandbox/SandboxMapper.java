package cn.ledgerlens.sandbox;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 租户沙箱会话配额与文件保存。 */
@Mapper
public interface SandboxMapper {
    /**
     * 获取租户级事务锁，串行检查沙箱会话配额。
     *
     * @param tenant 租户标识
     */
    void lockTenant(@Param("tenant") String tenant);

    /**
     * 为助手会话创建沙箱，已有沙箱时保留原记录。
     *
     * @param thread 沙箱所属的助手会话编号
     * @param tenant 租户标识
     * @return 新增行数，记录已存在时为零
     */
    int ensureSession(@Param("thread") UUID thread, @Param("tenant") String tenant);

    /**
     * 将沙箱会话的最后活动时间更新为当前时间。
     *
     * @param thread 沙箱所属的助手会话编号
     * @return 更新的会话行数
     */
    int touch(@Param("thread") UUID thread);

    /**
     * 统计租户最近 15 分钟内有活动的沙箱会话。
     *
     * @param tenant 租户标识
     * @return 活跃沙箱会话数
     */
    int sessionCount(@Param("tenant") String tenant);

    /**
     * 在沙箱中写入文件，若同名文件已存在则覆盖内容。
     *
     * @param thread 沙箱所属的助手会话编号
     * @param name 文件名
     * @param content 文件的二进制内容
     * @return 新增或更新的文件行数
     */
    int putFile(@Param("thread") UUID thread, @Param("name") String name, @Param("content") byte[] content);

    /**
     * 按文件名升序读取沙箱内的全部文件。
     *
     * @param thread 沙箱所属的助手会话编号
     * @return 文件名及对应的二进制内容列表
     */
    List<FileRow> files(@Param("thread") UUID thread);

    /**
     * 清理超过一天未活动的沙箱会话。
     *
     * @return 删除的会话数
     */
    int expire();

    /** 沙箱文件名与二进制内容。 */
    record FileRow(String name, byte[] content) {
    }
}
