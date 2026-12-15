package cn.ledgerlens.research.review;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 检查申请、复核列表和审计事件。 */
@Mapper
public interface ResearchRunMapper extends BaseMapper<ResearchRun> {
    /**
     * 获取租户级事务锁，使投研申请的查重、队列配额检查和入队串行执行。
     *
     * @param tenant 租户标识
     */
    void lockTenant(@Param("tenant") String tenant);

    /**
     * 在当前租户内确认估值快照是否存在。
     *
     * @param tenant 租户标识
     * @param id 待核验的快照编号
     * @return 匹配的快照编号，未找到时为空
     */
    Optional<UUID> snapshotId(@Param("tenant") String tenant, @Param("id") UUID id);

    /**
     * 读取复核所依据的原始估值快照。
     *
     * @param tenant 租户标识
     * @param id 快照编号
     * @return 导入人、创建时间和快照正文，未找到时返回 {@code null}
     */
    SnapshotRow evidence(@Param("tenant") String tenant, @Param("id") UUID id);

    /**
     * 按创建时间和任务编号升序查询本租户待复核的草稿，排除本人提交的申请。
     *
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param after 上一页最后一条申请的编号，首页传 {@code null}
     * @param limit 本页最多返回的记录数
     * @return 待复核申请列表
     */
    List<RunStore.Pending> pending(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("after") UUID after, @Param("limit") int limit);

    /**
     * 按事件序号读取本人任务的时间线，复核员可查看同租户其他人的任务。
     *
     * @param id 投研任务编号
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param reviewer 当前用户是否具有复核权限
     * @return 可见的审计事件，无权限或无事件时返回空列表
     */
    List<RunStore.Event> events(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer);

    /**
     * 为投研任务追加一条审计事件。
     *
     * @param run 投研任务编号
     * @param kind 事件类型
     * @param actor 操作人标识
     * @param detail 事件详情
     * @return 新增的事件行数
     */
    int appendEvent(@Param("run") UUID run, @Param("kind") String kind, @Param("actor") String actor,
        @Param("detail") String detail);

    /** 复核时使用的原始快照。 */
    record SnapshotRow(String importedBy, Instant createdAt, String payload) {
    }

    /**
     * 按租户、提交人和幂等键查询已有申请，供调用方核对请求指纹。
     *
     * @param tenant 租户标识
     * @param owner 提交人标识
     * @param key 请求幂等键
     * @return 仅包含任务编号和请求哈希的记录，未找到时返回 {@code null}
     */
    default ResearchRun findSubmission(String tenant, String owner, String key) {
        return selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .select(ResearchRun::getId, ResearchRun::getRequestHash)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getOwnerId, owner)
            .eq(ResearchRun::getRequestKey, key));
    }

    /**
     * 统计租户内排队中和执行中的投研任务。
     *
     * @param tenant 租户标识
     * @return 当前占用队列配额的任务数
     */
    default long activeCount(String tenant) {
        return selectCount(Wrappers.lambdaQuery(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .in(ResearchRun::getStatus, "QUEUED", "RUNNING"));
    }

    /**
     * 查询本人可用于追问的历史任务所关联的快照。
     *
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param id 上一次投研任务编号
     * @return 草稿、已通过、已驳回或待补充信息的任务对应的快照编号，其他情况为空
     */
    default Optional<UUID> previousSnapshot(String tenant, String owner, UUID id) {
        var row = selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .select(ResearchRun::getSnapshotId)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getOwnerId, owner)
            .eq(ResearchRun::getId, id)
            .in(ResearchRun::getStatus, "DRAFT", "APPROVED", "REJECTED", "NEEDS_INPUT"));
        return Optional.ofNullable(row).map(ResearchRun::getSnapshotId);
    }

    /**
     * 按租户和访问权限查询投研任务，复核员可查看同租户其他人的任务。
     *
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param reviewer 当前用户是否具有复核权限
     * @param id 投研任务编号
     * @return 可见的任务记录，任务不存在或无权查看时为空
     */
    default Optional<ResearchRun> visibleRun(String tenant, String owner, boolean reviewer, UUID id) {
        return Optional.ofNullable(selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getId, id)
            .eq(!reviewer, ResearchRun::getOwnerId, owner)));
    }

    /**
     * 仅对仍处于草稿状态的报告写入复核结论，避免重复审批。
     *
     * @param tenant 租户标识
     * @param id 投研任务编号
     * @param status 复核后的状态，取值为 APPROVED 或 REJECTED
     * @return 更新行数，未匹配到草稿时为零
     */
    default int decideDraft(String tenant, UUID id, String status) {
        return update(null, Wrappers.lambdaUpdate(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getId, id)
            .eq(ResearchRun::getStatus, "DRAFT")
            .set(ResearchRun::getStatus, status));
    }
}
