package cn.ledgerlens.research;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 跨期持仓基准与报告归属查询。 */
@Mapper
public interface HoldingMapper {
    List<HoldingChanges.Baseline> baselines(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("portfolio") String portfolio, @Param("currency") String currency, @Param("asOf") String asOf);

    Optional<ReportRow> ownedReport(@Param("tenant") String tenant, @Param("owner") String owner,
        @Param("id") UUID id);

    /** 已归档的估值结果及当前复核状态。 */
    record ReportRow(String status, String result) {
    }
}
