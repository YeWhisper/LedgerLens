package cn.ledgerlens.ops.asset;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 租户稳定版及灰度发布版本的关联查询。 */
@Mapper
public interface AssetRegistryMapper {
    List<PolicyRow> policies(@Param("tenant") String tenant, @Param("previousRef") String previousRef,
        @Param("currentRef") String currentRef);

    List<PublishedRow> published(@Param("tenant") String tenant, @Param("kind") String kind);

    /** 制度发布指针及对应正文。 */
    record PolicyRow(String name, int rollout, Integer stable, String stableBody, Integer candidate,
        String candidateBody) {
    }

    /** 同一资产的两个发布版本。 */
    record PublishedRow(String name, String stableBody, String candidateBody, int rollout) {
    }
}
