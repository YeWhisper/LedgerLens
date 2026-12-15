package cn.ledgerlens.research.review;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 工作台游标分页及报告快照联查。 */
@Mapper
public interface WorkspaceMapper {
    /**
     * 按创建时间和任务编号倒序分页查询可见报告，复核收件箱只展示他人提交的草稿。
     *
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param reviewer 当前用户是否具有复核权限
     * @param inbox 是否仅查看复核收件箱
     * @param before 上一页最后一条任务的编号，首页传 {@code null}
     * @param limit 本页最多返回的记录数
     * @return 本页报告及其组合和估值日期
     */
    List<ReviewWorkspace.Entry> history(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer, @Param("inbox") boolean inbox, @Param("before") UUID before,
        @Param("limit") int limit);

    /**
     * 在租户内按报告归属和复核权限查询报告及其估值快照。
     *
     * @param id 投研任务编号
     * @param tenant 租户标识
     * @param owner 当前用户标识
     * @param reviewer 当前用户是否具有复核权限
     * @return 报告及快照详情，不存在或无权查看时返回 {@code null}
     */
    DetailRow detail(@Param("id") UUID id, @Param("tenant") String tenant, @Param("owner") String owner,
        @Param("reviewer") boolean reviewer);

    /** 报告与估值快照关联字段。 */
    record DetailRow(String ownerId, String status, String question, String result, UUID snapshotId,
        String importedBy, String payload) {
    }
}
