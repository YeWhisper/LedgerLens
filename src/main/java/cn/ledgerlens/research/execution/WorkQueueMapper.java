package cn.ledgerlens.research.execution;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 按租约领取检查任务并有条件地写回结果。 */
@Mapper
public interface WorkQueueMapper {
    Candidate lockNext();

    int exhaust(@Param("id") UUID id);

    int startAttempt(@Param("attempt") int attempt, @Param("id") UUID id);

    int finish(@Param("status") String status, @Param("result") String result, @Param("id") UUID id,
        @Param("attempt") int attempt);

    int retryOrFail(@Param("status") String status, @Param("delay") int delay, @Param("id") UUID id,
        @Param("attempt") int attempt);

    /** 持有行锁的候选任务及其快照。 */
    record Candidate(UUID id, String tenant, String owner, UUID snapshotId, String question, String workflow,
        String status, int attempts, String payload) {
    }
}
