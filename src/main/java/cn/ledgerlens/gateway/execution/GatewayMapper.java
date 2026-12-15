package cn.ledgerlens.gateway.execution;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 助手任务入队、租约、会话证据与 SSE 事件。 */
@Mapper
public interface GatewayMapper extends BaseMapper<GatewayRun> {
    String latestEvidence(@Param("thread") UUID thread, @Param("tenant") String tenant, @Param("owner") String owner);

    void lockTenant(@Param("tenant") String tenant);

    int ensureThread(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("title") String title);

    int enqueue(@Param("task") Submission task);

    int linkChild(@Param("child") UUID child, @Param("run") UUID run);

    Optional<RunState> state(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("scopes") String scopes);

    List<Map<String, Object>> history(@Param("thread") UUID thread, @Param("tenant") String tenant,
        @Param("owner") String owner);

    List<Map<String, Object>> recentResearch(@Param("thread") UUID thread, @Param("tenant") String tenant,
        @Param("owner") String owner);

    List<Map<String, Object>> threads(@Param("tenant") String tenant, @Param("owner") String owner);

    GatewayRun lockNext();

    int startAttempt(@Param("attempt") int attempt, @Param("id") UUID id);

    int renew(@Param("id") UUID id, @Param("attempt") int attempt, @Param("epoch") int epoch);

    boolean ready(@Param("id") UUID id);

    int requeue(@Param("id") UUID id);

    int finish(@Param("state") String state, @Param("result") String result, @Param("id") UUID id);

    int retry(@Param("id") UUID id);

    int fail(@Param("id") UUID id);

    UUID lockLease(@Param("id") UUID id, @Param("attempt") int attempt, @Param("epoch") int epoch);

    List<UUID> parentRuns(@Param("child") UUID child);

    List<String> lockState(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner);

    int pause(@Param("id") UUID id);

    int resume(@Param("id") UUID id);

    int appendEvent(@Param("id") UUID id, @Param("event") String event);

    List<FrameRow> frames(@Param("id") UUID id, @Param("after") long after);

    /** 同一事务写入的任务、授权、计划及证据。 */
    record Submission(UUID id, UUID thread, String tenant, String owner, String fingerprint, String payload,
        String scopes, String plan, String mountedPlan, String traceId, String spanId, Boolean sampled,
        String investigation) {
    }

    /** 已校验归属及制度权限的任务状态。 */
    record RunState(UUID thread, String state, String result) {
    }

    /** 按游标返回的持久化事件。 */
    record FrameRow(long id, String event) {
    }

    default GatewayRun findSubmission(UUID id, String tenant, String owner) {
        return selectOne(Wrappers.lambdaQuery(GatewayRun.class)
            .select(GatewayRun::getThreadId, GatewayRun::getFingerprint)
            .eq(GatewayRun::getId, id)
            .eq(GatewayRun::getTenant, tenant)
            .eq(GatewayRun::getOwnerId, owner));
    }

    default long activeCount(String tenant) {
        return selectCount(Wrappers.lambdaQuery(GatewayRun.class)
            .eq(GatewayRun::getTenant, tenant)
            .in(GatewayRun::getState, "QUEUED", "RUNNING", "PAUSED"));
    }

    default boolean activeThread(UUID thread) {
        return exists(Wrappers.lambdaQuery(GatewayRun.class)
            .eq(GatewayRun::getThreadId, thread)
            .in(GatewayRun::getState, "QUEUED", "RUNNING", "PAUSED"));
    }
}
