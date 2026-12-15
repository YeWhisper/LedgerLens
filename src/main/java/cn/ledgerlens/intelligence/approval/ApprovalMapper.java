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
    String lockFlow(@Param("run") UUID run, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("thread") UUID thread, @Param("epoch") int epoch, @Param("attempt") int attempt);

    int request(@Param("id") UUID id, @Param("run") UUID run, @Param("tenant") String tenant,
        @Param("subject") String subject, @Param("thread") UUID thread, @Param("tool") String tool,
        @Param("hash") String hash, @Param("arguments") String arguments);

    GateRow lockRequest(@Param("run") UUID run, @Param("tenant") String tenant, @Param("subject") String subject,
        @Param("tool") String tool, @Param("hash") String hash);

    int beginExecution(@Param("id") UUID id);

    int expireApproved(@Param("id") UUID id);

    int saveReceipt(@Param("receipt") String receipt, @Param("id") UUID id);

    List<PendingRow> pending(@Param("tenant") String tenant, @Param("run") UUID run,
        @Param("reviewer") boolean reviewer, @Param("subject") String subject);

    int decide(@Param("status") String status, @Param("reason") String reason, @Param("reviewer") String reviewer,
        @Param("id") UUID id);

    List<HITLStore.Expiry> expired();

    int expirePending(@Param("id") UUID id);

    Optional<String> lockOwner(@Param("run") UUID run, @Param("tenant") String tenant, @Param("id") UUID id);

    UUID lockRun(@Param("run") UUID run);

    int appendEvent(@Param("run") UUID run, @Param("event") String event);

    /** 工具调用对应的审批状态及可重放收据。 */
    record GateRow(UUID id, String status, String receipt) {
    }

    /** 审批队列中尚未过期的调用参数。 */
    record PendingRow(UUID id, UUID runId, String tool, String arguments, Instant expiresAt) {
    }
}
