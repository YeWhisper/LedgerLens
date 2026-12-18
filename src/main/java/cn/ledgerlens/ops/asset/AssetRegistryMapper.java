package cn.ledgerlens.ops.asset;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 租户稳定版及灰度发布版本的关联查询。 */
@Mapper
public interface AssetRegistryMapper {
    /**
     * 查询稳定版或候选版中引用前期或本期制度的知识资产。
     *
     * @param tenant 租户标识
     * @param previousRef 前期制度引用标识
     * @param currentRef 本期制度引用标识
     * @return 匹配的制度版本号、正文和灰度比例
     */
    List<PolicyRow> policies(@Param("tenant") String tenant, @Param("previousRef") String previousRef,
        @Param("currentRef") String currentRef);

    /**
     * 查询指定类型中已配置发布版本或曾有发布记录的资产。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @return 按名称排列的稳定版正文、候选版正文和灰度比例
     */
    List<PublishedRow> published(@Param("tenant") String tenant, @Param("kind") String kind);

    /**
     * 关闭本地缓存时按资产主键查询，避免为了一个名称读取同类资产的全部正文。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @param name 资产名称
     * @return 该资产的稳定版和候选版，不存在或从未发布时返回 {@code null}
     */
    PublishedRow publishedOne(@Param("tenant") String tenant, @Param("kind") String kind, @Param("name") String name);

    /**
     * 查询已明确下线的资产名称，排除只有草稿且从未发布过的资产。
     *
     * @param tenant 租户标识
     * @param kind 资产类型
     * @return 用于屏蔽同名内置资产的名称列表
     */
    List<String> disabledNames(@Param("tenant") String tenant, @Param("kind") String kind);

    /** 制度发布指针及对应正文。
     * @param name 制度名称
     * @param rollout 发布指针
     * @param stable 稳定版标识
     * @param stableBody 稳定版正文
     * @param candidate 候选版标识
     * @param candidateBody 候选版正文
     */
    record PolicyRow(String name, int rollout, Integer stable, String stableBody, Integer candidate,
        String candidateBody) {
    }

    /**
     * 同一资产的两个发布版本。
     *
     * @param name 资产名称
     * @param stableBody 稳定版配置正文
     * @param candidateBody 灰度候选版配置正文，未灰度时为空
     * @param rollout 命中候选版的用户分桶比例，单位为百分比
     */
    record PublishedRow(String name, String stableBody, String candidateBody, int rollout) {
    }
}
