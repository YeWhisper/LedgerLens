package cn.ledgerlens.sandbox;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 租户沙箱会话配额与文件保存。 */
@Mapper
public interface SandboxMapper {
    void lockTenant(@Param("tenant") String tenant);

    int ensureSession(@Param("thread") UUID thread, @Param("tenant") String tenant);

    int touch(@Param("thread") UUID thread);

    int sessionCount(@Param("tenant") String tenant);

    int putFile(@Param("thread") UUID thread, @Param("name") String name, @Param("content") byte[] content);

    List<FileRow> files(@Param("thread") UUID thread);

    int expire();

    /** 沙箱文件名与二进制内容。 */
    record FileRow(String name, byte[] content) {
    }
}
