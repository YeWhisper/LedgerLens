package cn.ledgerlens.intelligence.approval;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 工具审批的授权校验、状态变更与收据。 */
@Mapper
public interface ApprovalMapper {
    /**
     * 核对任务归属、会话和执行轮次，在网关与流程租约均有效时锁定流程。
     *
     * @param run 网关任务编号
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param thread 助手会话编号
     * @param epoch 任务恢复轮次
     * @param attempt 本次执行的尝试序号
     * @return 当前流程状态，条件不满足时返回 {@code null}
     */
    String lockFlow(@Param("run") UUID run, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("thread") UUID thread, @Param("epoch") int epoch, @Param("attempt") int attempt);

    /**
     * 登记工具审批申请，同一任务中相同工具和参数哈希只登记一次。
     *
     * @param id 工具审批申请编号
     * @param run 网关任务编号
     * @param tenant 租户标识
     * @param subject 当前用户标识
     * @param thread 助手会话编号
     * @param tool 工具名称
     * @param hash 工具调用参数的哈希值
     * @param arguments 工具调用参数 JSON
     * @return 新增行数，重复申请时为零
     */
    int request(@Param("id") UUID id, @Param("run") UUID run, @Param("tenant") String tenant,
        @Param("subject") String subject, @Param("thread") UUID thread, @Param("tool") String tool,
        @Param("hash") String hash, @Param("arguments") String arguments);

    /**
     * 按任务、申请人、工具和参数哈希锁定审批申请。
     *
     * @param run 网关任务编号
     * @param tenant 租户标识
     * @param subject 申请人标识
     * @param tool 工具名称
     * @param hash 工具调用参数的哈希值
     * @return 申请编号、审批状态和执行收据，未找到时返回 {@code null}
     */
    GateRow lockRequest(@Param("run") UUID run, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("tool") String tool, @Param("hash") String hash);

    /**
     * 将尚未过期的已批准申请切换为执行中，避免重复执行。
     *
     * @param id 工具审批申请编号
     * @return 更新行数，为零表示未取得执行权
     */
    int beginExecution(@Param("id") UUID id);

    /**
     * 将仍处于已批准状态的申请标记为过期，供取得执行权失败时调用。
     *
     * @param id 工具审批申请编号
     * @return 更新行数，申请不处于已批准状态时为零
     */
    int expireApproved(@Param("id") UUID id);

    /**
     * 保存工具执行收据并将执行中的申请标记为已消费。
     *
     * @param receipt 可供重放的工具执行收据 JSON
     * @param id 工具审批申请编号
     * @return 更新行数，申请不在执行中时为零
     */
    int saveReceipt(@Param("receipt") String receipt, @Param("id") UUID id);

    /**
     * 按创建时间查询任务中尚未过期的待审批申请，非复核员仅可查看本人申请。
     *
     * @param tenant 租户标识
     * @param run 网关任务编号
     * @param reviewer 当前用户是否具有复核权限
     * @param subject 当前用户标识
     * @return 当前用户可见的待审批申请列表
     */
    List<PendingRow> pending(@Param("tenant") String tenant, @Param("run") UUID run,
        @Param("reviewer") boolean reviewer, @Param("subject") String subject);

    /**
     * 对未过期的待审批申请记录审批决定、理由、审批人和时间。
     *
     * @param status 批准或拒绝后的状态
     * @param reason 审批理由
     * @param reviewer 审批人标识
     * @param id 工具审批申请编号
     * @return 更新行数，申请已处理或已过期时为零
     */
    int decide(@Param("status") String status, @Param("reason") String reason, @Param("reviewer") String reviewer,
        @Param("id") UUID id);

    /**
     * 按到期时间查询已超时但仍待审批的申请。
     *
     * @return 最多 32 条待处理的过期申请
     */
    List<HITLStore.Expiry> expired();

    /**
     * 仅将已到期且仍待审批的申请标记为过期。
     *
     * @param id 工具审批申请编号
     * @return 更新行数，没有符合条件的申请时为零
     */
    int expirePending(@Param("id") UUID id);

    /**
     * 通过审批申请锁定该租户下对应的流程实例。
     *
     * @param run 网关任务编号
     * @param tenant 租户标识
     * @param id 工具审批申请编号
     * @param expiry 到期清理不等待其他实例持有的行锁，留给下一轮重试
     * @return 流程所有者及当前等待状态，未匹配时为空
     */
    Optional<Owner> lockOwner(@Param("run") UUID run, @Param("tenant") String tenant, @Param("id") UUID id,
        @Param("expiry") boolean expiry);

    /**
     * 锁定审批申请关联的网关任务。
     *
     * @param run 网关任务编号
     * @return 已锁定的任务编号，未找到时返回 {@code null}
     */
    UUID lockRun(@Param("run") UUID run);

    /**
     * 将工具审批事件写入网关任务的事件流。
     *
     * @param run 网关任务编号
     * @param event 事件内容的 JSON 字符串
     * @return 新增的事件行数
     */
    int appendEvent(@Param("run") UUID run, @Param("event") String event);

    /** 流程及网关是否仍在为本次申请等待。 */
    record Owner(String user, boolean waiting) {
    }

    /** 工具调用对应的审批状态及可重放收据。 */
    record GateRow(UUID id, String status, String receipt) {
    }

    /** 审批队列中尚未过期的调用参数。 */
    record PendingRow(UUID id, UUID runId, String tool, String arguments, Instant expiresAt) {
    }
}
