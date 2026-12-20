package cn.ledgerlens.research;

import cn.ledgerlens.research.Domain.Position;
import cn.ledgerlens.research.Domain.Report;
import cn.ledgerlens.research.Domain.Snapshot;
import cn.ledgerlens.research.HoldingChanges.Change;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.JsonCodec;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 核对跨期持仓列表的风险优先级、权重差排序及单只证券追问的一致性。 */
class HoldingChangesTest {
    private final HoldingMapper mapper = mock(HoldingMapper.class);
    private final JsonCodec json = mock(JsonCodec.class);
    private final HoldingChanges service = new HoldingChanges(mapper, json);
    private final Identity user = new Identity("bank-a", "analyst", Set.of("research"));

    @Test
    void ordersByRiskThenRoundedAbsoluteDeltaThenInstrument() {
        UUID previous = report("APPROVED", "2025-01-01", position("A", "100000"), position("P", "100000"),
            position("OLD", "200000"), position("C", "400000"), position("D", "200000"));
        UUID current = report("DRAFT", "2025-01-02", position("A", "110000"), position("P", "89999.99"),
            position("NEW", "100000"), position("C", "500000"), position("D", "200000.01"));

        var changes = service.compare(user, current, previous).changes();

        // D 仅高于限额一分钱，仍优先于持续超限的 C。P 的实际降幅略大于 A 的涨幅，展示值同幅。
        assertThat(changes).extracting(Change::instrument).containsExactly("D", "C", "OLD", "NEW", "A", "P");
        assertThat(changes).extracting(Change::deltaPoints)
            .containsExactly("0.0000", "10.0000", "-20.0000", "10.0000", "1.0000", "-1.0000");
        assertThat(changes.get(0).risk()).isEqualTo("新增超限");
        assertThat(changes.get(1).risk()).isEqualTo("持续超限");
        var focus = new HoldingChanges.Focus(current, previous, "P");
        assertThat(service.select(user, focus).change()).isEqualTo(changes.get(5));
    }

    private UUID report(String status, String date, Position... positions) {
        UUID id = UUID.randomUUID();
        var snapshot = new Snapshot("组合", LocalDate.parse(date), "CNY", "来源", "制度",
            new BigDecimal("20"), List.of(positions));
        var report = new Report(UUID.randomUUID(), snapshot.portfolio(), snapshot.asOf(), snapshot.currency(),
            snapshot.sourceRef(), snapshot.overview(), snapshot.concentration(), "已检查");
        when(mapper.ownedReport(user.tenant(), user.user(), id))
            .thenReturn(Optional.of(new HoldingMapper.ReportRow(status, date)));
        when(json.read(date, Report.class)).thenReturn(report);
        return id;
    }

    private static Position position(String instrument, String value) {
        return new Position(instrument, new BigDecimal(value));
    }
}
