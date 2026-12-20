package cn.ledgerlens.security.login;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 员工申请与岗位审批。申请表不参与身份认证。 */
@Mapper
public interface RegistrationMapper {
    /**
     * 登记员工申请，仅允许原子替换本租户同一工号已满七天的申请。
     *
     * @param id 本次申请编号
     * @param tenant 工作台所属租户
     * @param username 员工工号
     * @param fullName 线下核验的姓名
     * @param hash 申请时设置的口令摘要
     * @return 新增或替换时为一，已有有效申请或工号属于其他租户时为零
     */
    int submit(@Param("id") UUID id, @Param("tenant") String tenant, @Param("username") String username,
        @Param("fullName") String fullName, @Param("hash") String hash);

    /**
     * 如工号已被存量账号占用，立即清除本事务刚写入的重复申请。
     *
     * @param id 本次提交的编号
     * @return 删除行数，工号仍可用时为零
     */
    int discardDuplicate(@Param("id") UUID id);

    /**
     * 按提交顺序查看租户内待审批的员工，不读取密码摘要。
     *
     * @param tenant 运营员所属租户
     * @param username 可选的精确工号
     * @return 最早提交的五十份有效申请
     */
    List<Application> pending(@Param("tenant") String tenant, @Param("username") String username);

    /**
     * 原子移出申请并将原密码摘要转入新账号，禁止更新已有账号。
     *
     * @param tenant 运营员所属租户
     * @param id 线下核实的申请编号
     * @param role 经授权的业务岗位
     * @return 启用的工号，无匹配申请或账号已存在时返回 {@code null}
     */
    String approve(@Param("tenant") String tenant, @Param("id") UUID id, @Param("role") String role);

    /**
     * 移除本租户内的未处理申请，同时销毁其中的凭据。
     *
     * @param tenant 工作台所属租户
     * @param id 待移除的申请编号
     * @return 移除的工号，申请已被处理或过期时返回 {@code null}
     */
    String discard(@Param("tenant") String tenant, @Param("id") UUID id);

    /** 运营员线下核实身份所需的申请信息。 */
    record Application(UUID id, String username, String fullName, Instant submittedAt) {}
}
