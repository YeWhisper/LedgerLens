package cn.ledgerlens.ops.asset;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 运营资产版本、发布指针及审计历史。 */
@Mapper
public interface AssetMapper {
    List<AssetService.Asset> assets(@Param("tenant") String tenant);

    Optional<AssetService.Asset> findAsset(@Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name, @Param("lock") boolean lock);

    List<VersionRow> versions(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name);

    List<AssetService.Release> releases(@Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name);

    Optional<String> version(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version);

    int ensureAsset(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("source") String source);

    int saveVersion(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version, @Param("body") String body, @Param("author") String author);

    int advanceRevision(@Param("latest") int latest, @Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name);

    boolean fullyReleased(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version);

    int publish(@Param("stable") Integer stable, @Param("candidate") Integer candidate, @Param("percent") int percent,
        @Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name);

    int recordRelease(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("revision") long revision, @Param("action") String action, @Param("version") Integer version,
        @Param("percent") int percent, @Param("actor") String actor, @Param("reason") String reason);

    List<SkillRow> stableSkills(@Param("tenant") String tenant);

    void lockHub(@Param("tenant") String tenant);

    /** 运营配置的历史版本。 */
    record VersionRow(int version, String body, String author, Instant created) {
    }

    /** 当前稳定版技能的名称和定义。 */
    record SkillRow(String name, String body) {
    }
}
