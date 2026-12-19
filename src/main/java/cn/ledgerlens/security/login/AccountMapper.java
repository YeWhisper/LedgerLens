package cn.ledgerlens.security.login;

import java.time.Instant;
import java.util.UUID;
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
     * @param username 原始用户名，优先精确匹配存量账号
     * @param normalized 新员工注册时统一为小写的工号
     * @return 用于身份验证的账号信息，无可用账号时返回 {@code null}
     */
    Account enabledAccount(@Param("username") String username, @Param("normalized") String normalized);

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

    /**
     * 登记签发的工作台会话，绑定验密时的岗位。
     *
     * @param id JWT 的唯一标识
     * @param account 已验证的账号
     * @param expiresAt 令牌的绝对到期时间
     */
    void openSession(@Param("id") String id, @Param("account") Account account, @Param("expiresAt") Instant expiresAt);

    /**
     * 复核会话与当前租户、账号、岗位及启用状态。
     *
     * @param id 通过验签的会话标识
     * @param tenant 令牌租户
     * @param username 令牌主体
     * @return 是否允许本次访问
     */
    boolean activeSession(@Param("id") String id, @Param("tenant") String tenant, @Param("username") String username);

    /**
     * 删除指定会话，改密时一次撤销该账号的全部会话。
     *
     * @param username 已认证的账号
     * @param id 当前会话标识，改密时传入 {@code null}
     * @return 实际撤销的会话数
     */
    int revoke(@Param("username") String username, @Param("id") String id);

    /**
     * 在原口令、租户和账号状态仍匹配时更新密码。
     *
     * @param account 验密时读取的账号
     * @param hash 新密码摘要
     * @return 更新行数，并发改密或账号不可用时为零
     */
    int changePassword(@Param("account") Account account, @Param("hash") String hash);

    /**
     * 按请求来源占用一分钟内的认证额度，所有实例共用计数。
     *
     * @param key 来源和业务类型的摘要
     * @param limit 窗口内请求上限
     * @return 成功占用返回一，已达到上限返回零
     */
    int acquire(@Param("key") String key, @Param("limit") int limit);

    /** 分批清理过期会话、过期限流记录和超过七天的申请。 */
    void purgeExpired();

    /**
     * 在业务事务内追加账号操作记录。
     *
     * @param event 操作人、目标账号和链路信息
     */
    void audit(@Param("event") Event event);

    /** 账号安全审计，只保留可用于追溯的业务标识。 */
    record Event(UUID id, String traceId, String tenant, String actor, String action, String username,
                 UUID applicationId, String role) {}

    /** 登录时校验的账号数据，仅在认证模块内使用。 */
    record Account(String name, String tenant, String role, String hash) {
        @Override
        public String toString() {
            return "Account[redacted]";
        }
    }
}
