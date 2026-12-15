package cn.ledgerlens.research;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 跨期持仓基准与报告归属查询。 */
@Mapper
public interface HoldingMapper {
    /**
     * 查询同一组合、同一币种下早于本期且含集中度和概览数据的已通过报告。
     *
     * @param tenant 租户标识
     * @param owner 报告提交人标识
     * @param portfolio 投资组合标识
     * @param currency 计价币种
     * @param asOf 本期估值日期，不含当天
     * @return 按估值日期倒序排列的基准候选，最多 60 条
     */
    List<HoldingChanges.Baseline> baselines(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("portfolio") String portfolio, @Param("currency") String currency, @Param("asOf") String asOf);

    /**
     * 在租户内按提交人和任务编号读取报告。
     *
     * @param tenant 租户标识
     * @param owner 报告提交人标识
     * @param id 投研任务编号
     * @return 报告状态和结果，不存在或不属于该用户时为空
     */
    Optional<ReportRow> ownedReport(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("id") UUID id);

    /** 已归档的估值结果及当前复核状态。 */
    record ReportRow(String status, String result) {
    }
}
