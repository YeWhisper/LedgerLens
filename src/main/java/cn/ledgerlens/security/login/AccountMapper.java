package cn.ledgerlens.security.login;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 工作台账号初始化及并发登录状态更新。 */
@Mapper
public interface AccountMapper {
    boolean existsByUsername(@Param("username") String username);

    int initialize(@Param("username") String username, @Param("hash") String hash, @Param("role") String role);

    Account enabledAccount(@Param("username") String username);

    int failed(@Param("username") String username, @Param("hash") String hash);

    int authenticated(@Param("username") String username, @Param("hash") String hash, @Param("tenant") String tenant,
        @Param("role") String role);

    /** 登录时校验的账号数据，仅在认证模块内使用。 */
    record Account(String name, String tenant, String role, String hash) {
    }
}
