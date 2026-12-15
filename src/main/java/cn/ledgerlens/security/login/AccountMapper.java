package cn.ledgerlens.security.login;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 工作台账号初始化及并发登录状态更新。 */
@Mapper
public interface AccountMapper {
    /**
     * 查询工作台是否已登记该用户名。
     *
     * @param username 工作台用户名
     * @return 用户名已存在时为真，包括已停用的账号
     */
    boolean existsByUsername(@Param("username") String username);

    /**
     * 在本地工作台租户中创建初始账号，保留同名账号的原有配置。
     *
     * @param username 工作台用户名
     * @param hash 密码哈希值
     * @param role 账号角色
     * @return 新增行数，用户名已存在时为零
     */
    int initialize(@Param("username") String username, @Param("hash") String hash, @Param("role") String role);

    /**
     * 查询已启用且当前未被锁定的登录账号。
     *
     * @param username 工作台用户名
     * @return 用于身份验证的账号信息，无可用账号时返回 {@code null}
     */
    Account enabledAccount(@Param("username") String username);

    /**
     * 对仍可登录且密码哈希未变的账号累计失败次数，连续失败五次后锁定五分钟。
     *
     * @param username 工作台用户名
     * @param hash 密码哈希值
     * @return 更新行数，账号不可用或密码哈希不匹配时为零
     */
    int failed(@Param("username") String username, @Param("hash") String hash);

    /**
     * 登录验证成功后核对账号信息，清除连续失败计数和锁定时间。
     *
     * @param username 工作台用户名
     * @param hash 密码哈希值
     * @param tenant 租户标识
     * @param role 账号角色
     * @return 更新行数，账号已不可用或登录信息不再匹配时为零
     */
    int authenticated(@Param("username") String username, @Param("hash") String hash, @Param("tenant") String tenant,
        @Param("role") String role);

    /** 登录时校验的账号数据，仅在认证模块内使用。 */
    record Account(String name, String tenant, String role, String hash) {
    }
}
