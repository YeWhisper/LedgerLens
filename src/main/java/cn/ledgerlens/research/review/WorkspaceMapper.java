package cn.ledgerlens.research.review;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 工作台游标分页及报告快照联查。 */
@Mapper
public interface WorkspaceMapper {
    List<ReviewWorkspace.Entry> history(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer, @Param("inbox") boolean inbox, @Param("before") UUID before,
        @Param("limit") int limit);

    DetailRow detail(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer);

    /** 报告与估值快照关联字段。 */
    record DetailRow(String ownerId, String status, String question, String result, UUID snapshotId,
        String importedBy, String payload) {
    }
}
