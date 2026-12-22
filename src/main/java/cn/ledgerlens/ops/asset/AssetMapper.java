package cn.ledgerlens.ops.asset;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 运营资产版本、发布指针及审计历史。 */
@Mapper
public interface AssetMapper {
    /**
     * 按类型和名称查询租户的运营资产。
     *
     * @param tenant 租户标识
     * @return 资产列表及各自的版本与发布信息
     */
    List<AssetService.Asset> assets(@Param("tenant") String tenant);

    /**
     * 按租户、类型和名称查找资产，可在变更前锁定资产记录。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param lock 是否对匹配的资产行加更新锁
     * @return 资产及当前版本信息，未找到时为空
     */
    Optional<AssetService.Asset> findAsset(@Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name, @Param("lock") boolean lock);

    /**
     * 按版本号倒序查询资产的历史版本。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @return 最近 100 版正文及作者、创建时间，研究助手及模型额外保留仍生效的稳定版和灰度版
     */
    List<VersionRow> versions(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name);

    /**
     * 按修订号倒序查询资产的发布历史。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @return 最近的发布记录，最多 100 条
     */
    List<AssetService.Release> releases(@Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name);

    /**
     * 查询资产指定版本的正文。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param version 资产版本号
     * @return 版本正文 JSON，未找到时为空
     */
    Optional<String> version(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version);

    /**
     * 资产不存在时登记资产及其来源。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param source 资产来源
     * @return 新增行数，资产已存在时为零
     */
    int ensureAsset(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("source") String source);

    /**
     * 为资产新增一个版本并记录作者。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param version 资产版本号
     * @param body 资产版本的 JSON 正文
     * @param author 版本作者标识
     * @return 新增的版本行数
     */
    int saveVersion(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version, @Param("body") String body, @Param("author") String author);

    /**
     * 更新最新版本号并递增资产修订号。
     *
     * @param latest 最新的资产版本号
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @return 更新的资产行数
     */
    int advanceRevision(@Param("latest") int latest, @Param("tenant") String tenant, @Param("kind") String kind,
        @Param("name") String name);

    /**
     * 检查指定版本是否曾全量发布。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param version 资产版本号
     * @return 存在发布比例为 100% 的记录时为真
     */
    boolean fullyReleased(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("version") int version);

    /**
     * 设置稳定版、候选版和灰度比例，并递增资产修订号。
     *
     * @param stable 稳定版版本号，可为空
     * @param candidate 候选版版本号，可为空
     * @param percent 灰度发布百分比
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @return 更新的资产行数
     */
    int publish(@Param("stable") Integer stable, @Param("candidate") Integer candidate, @Param("percent") int percent,
        @Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name);

    /**
     * 记录一次资产发布操作及其原因。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @param revision 操作后的资产修订号
     * @param action 发布操作类型
     * @param version 本次操作涉及的版本号，可为空
     * @param percent 发布比例，单位为百分比
     * @param actor 操作人标识
     * @param reason 操作原因
     * @return 新增的发布记录数
     */
    int recordRelease(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name,
        @Param("revision") long revision, @Param("action") String action, @Param("version") Integer version,
        @Param("percent") int percent, @Param("actor") String actor, @Param("reason") String reason);

    /**
     * 按名称查询租户已配置稳定版的技能。
     *
     * @param tenant 租户标识
     * @return 技能名称和对应稳定版正文列表
     */
    List<SkillRow> stableSkills(@Param("tenant") String tenant);

    /**
     * 获取租户级事务锁，串行应用同一租户的技能清单。
     *
     * @param tenant 租户标识
     */
    void lockHub(@Param("tenant") String tenant);

    /** 运营配置的历史版本。 */
    record VersionRow(int version, String body, String author, Instant created) {
    }

    /** 当前稳定版技能的名称和定义。 */
    record SkillRow(String name, String body) {
    }
}
