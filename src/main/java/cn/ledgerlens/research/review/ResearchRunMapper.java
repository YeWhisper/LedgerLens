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
    void lockTenant(@Param("tenant") String tenant);

    Optional<UUID> snapshotId(@Param("tenant") String tenant, @Param("id") UUID id);

    SnapshotRow evidence(@Param("tenant") String tenant, @Param("id") UUID id);

    List<RunStore.Pending> pending(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("after") UUID after, @Param("limit") int limit);

    List<RunStore.Event> events(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer);

    int appendEvent(@Param("run") UUID run, @Param("kind") String kind, @Param("actor") String actor,
        @Param("detail") String detail);

    /** 复核时使用的原始快照。 */
    record SnapshotRow(String importedBy, Instant createdAt, String payload) {
    }

    default ResearchRun findSubmission(String tenant, String owner, String key) {
        return selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .select(ResearchRun::getId, ResearchRun::getRequestHash)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getOwnerId, owner)
            .eq(ResearchRun::getRequestKey, key));
    }

    default long activeCount(String tenant) {
        return selectCount(Wrappers.lambdaQuery(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .in(ResearchRun::getStatus, "QUEUED", "RUNNING"));
    }

    default Optional<UUID> previousSnapshot(String tenant, String owner, UUID id) {
        var row = selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .select(ResearchRun::getSnapshotId)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getOwnerId, owner)
            .eq(ResearchRun::getId, id)
            .in(ResearchRun::getStatus, "DRAFT", "APPROVED", "REJECTED", "NEEDS_INPUT"));
        return Optional.ofNullable(row).map(ResearchRun::getSnapshotId);
    }

    default Optional<ResearchRun> visibleRun(String tenant, String owner, boolean reviewer, UUID id) {
        return Optional.ofNullable(selectOne(Wrappers.lambdaQuery(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getId, id)
            .eq(!reviewer, ResearchRun::getOwnerId, owner)));
    }

    default int decideDraft(String tenant, UUID id, String status) {
        return update(null, Wrappers.lambdaUpdate(ResearchRun.class)
            .eq(ResearchRun::getTenant, tenant)
            .eq(ResearchRun::getId, id)
            .eq(ResearchRun::getStatus, "DRAFT")
            .set(ResearchRun::getStatus, status));
    }
}
