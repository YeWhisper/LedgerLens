package cn.ledgerlens.ops.asset;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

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

    /** 制度发布指针及对应正文。 */
    record PolicyRow(String name, int rollout, Integer stable, String stableBody, Integer candidate,
        String candidateBody) {
    }

    /** 同一资产的两个发布版本。 */
    record PublishedRow(String name, String stableBody, String candidateBody, int rollout) {
    }
}
