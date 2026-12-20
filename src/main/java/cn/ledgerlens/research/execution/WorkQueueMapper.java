package cn.ledgerlens.research.execution;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 按租约领取检查任务并有条件地写回结果。 */
@Mapper
public interface WorkQueueMapper {
    /**
     * 跳过已锁定的行，锁定一条到期可执行或租约已失效的投研任务。
     *
     * @return 候选任务及其估值快照，暂无可领任务时返回 {@code null}
     */
    Candidate lockNext();

    /**
     * 将领取时已锁定、快照无效或次数耗尽的任务标记为失败并清除租约。
     *
     * @param id 投研任务编号
     * @return 更新的任务行数
     */
    int failLocked(@Param("id") UUID id);

    /**
     * 将任务置为运行中，记录本次尝试序号并签发租约。
     *
     * @param attempt 本次执行的尝试序号
     * @param id 投研任务编号
     * @return 更新的任务行数
     */
    int startAttempt(@Param("attempt") int attempt, @Param("id") UUID id);

    /**
     * 仅在任务仍运行、尝试序号匹配且租约有效时写入结果并释放租约。
     *
     * @param status 执行结束后的任务状态
     * @param result 执行结果的 JSON 字符串
     * @param id 投研任务编号
     * @param attempt 本次执行的尝试序号
     * @return 更新行数，为零表示本次结果未写入
     */
    int finish(@Param("status") String status, @Param("result") String result, @Param("id") UUID id,
        @Param("attempt") int attempt);

    /**
     * 在本次执行租约仍有效时释放租约，记录重试或失败状态及下次可用时间。
     *
     * @param status 重新排队或失败的任务状态
     * @param delay 重试等待秒数
     * @param id 投研任务编号
     * @param attempt 本次执行的尝试序号
     * @return 更新行数，为零表示本次尝试已无权更新任务
     */
    int retryOrFail(@Param("status") String status, @Param("delay") int delay, @Param("id") UUID id,
        @Param("attempt") int attempt);

    /** 持有行锁的候选任务及其快照。 */
    record Candidate(UUID id, String tenant, String owner, UUID snapshotId, String question, String workflow,
        String status, int attempts, String payload) {
    }
}
