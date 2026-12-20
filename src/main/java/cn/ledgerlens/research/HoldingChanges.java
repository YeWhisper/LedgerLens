package cn.ledgerlens.research;

import cn.ledgerlens.research.Domain.Exposure;
import cn.ledgerlens.research.Domain.Report;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.JsonCodec;
import cn.ledgerlens.shared.Problem;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 只在研究员自己的同组合、同币种报告之间比较，以已签核的较早一期为基准。 */
@Service
public class HoldingChanges {
    private final HoldingMapper mapper;
    private final JsonCodec json;

    public HoldingChanges(HoldingMapper mapper, JsonCodec json) {
        this.mapper = mapper;
        this.json = json;
    }

    @Transactional(rollbackFor = Exception.class, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Comparison compare(Identity user, UUID runId, UUID baselineId) {
        var valuation = read(user, runId);
        var current = valuation.period();
        var options = mapper.baselines(user.tenant(), user.user(), current.portfolio(), current.currency(),
            current.asOf());
        if (baselineId == null && options.isEmpty()) {
            return new Comparison(options, null, current, List.of());
        }
        var previous = baseline(user, current, baselineId == null ? options.get(0).runId() : baselineId);
        var instruments = new HashSet<>(previous.positions().keySet());
        instruments.addAll(valuation.positions().keySet());
        var changes = instruments.stream().map(code -> calculateChange(previous, valuation, code))
            .sorted(Comparator.comparing((RankedChange c) -> !c.change().risk().equals("新增超限"))
                .thenComparing(c -> !c.change().exceedsLimit())
                .thenComparing(RankedChange::absoluteDelta, Comparator.reverseOrder())
                .thenComparing(c -> c.change().instrument()))
            .map(RankedChange::change)
            .toList();
        return new Comparison(options, previous.period(), current, changes);
    }

    /** 追问按主键重读，不能依赖前端的差额、持仓状态或候选列表。 */
    public Selection select(Identity user, Focus focus) {
        var current = read(user, focus.runId());
        var previous = baseline(user, current.period(), focus.baselineId());
        var selected = calculateChange(previous, current, focus.instrument());
        return new Selection(previous.period(), current.period(), selected.change());
    }

    private Valuation baseline(Identity user, Period current, UUID id) {
        var valuation = read(user, id);
        var previous = valuation.period();
        if (!"APPROVED".equals(previous.status()) || previous.asOf().compareTo(current.asOf()) >= 0
            || !current.portfolio().equals(previous.portfolio()) || !current.currency().equals(previous.currency())) {
            throw Problem.bad("INCOMPATIBLE_BASELINE");
        }
        return valuation;
    }

    private Valuation read(Identity user, UUID id) {
        if (!user.scopes().contains("research")) {
            throw new Problem(HttpStatus.FORBIDDEN, "RESEARCH_REQUIRED");
        }
        var row = mapper.ownedReport(user.tenant(), user.user(), id).orElseThrow(Problem::missing);
        String status = row.status();
        if (!Set.of("APPROVED", "DRAFT").contains(status)) {
            throw Problem.conflict("REPORT_NOT_COMPARABLE");
        }
        Report report = json.read(row.result(), Report.class);
        if (report.overview() == null || report.concentration() == null) {
            throw Problem.conflict("REPORT_NOT_COMPARABLE");
        }
        var positions = new HashMap<String, BigDecimal>();
        for (Exposure p : report.concentration().exposures()) {
            positions.put(p.instrument(), p.marketValue());
        }
        var period = new Period(id, report.snapshotId(), status, report.portfolio(), report.asOf().toString(),
            report.currency(), report.sourceRef(), report.concentration().policyRef(),
            report.concentration().limitPct(), report.overview().totalMarketValue());
        return new Valuation(period, positions);
    }

    private static RankedChange calculateChange(Valuation previous, Valuation current, String code) {
        BigDecimal before = previous.positions().getOrDefault(code, BigDecimal.ZERO);
        BigDecimal after = current.positions().getOrDefault(code, BigDecimal.ZERO);
        if (before.signum() == 0 && after.signum() == 0) {
            throw Problem.bad("UNKNOWN_INSTRUMENT");
        }
        BigDecimal priorTotal = previous.period().total();
        BigDecimal total = current.period().total();
        // 权重差只舍入一次。是否超限始终用未舍入的比例判定，另按原限额重算本期，区分权重与限额变化。
        BigDecimal delta = after.multiply(priorTotal).subtract(before.multiply(total));
        boolean wasOver = over(before, priorTotal, previous.period().limitPct());
        boolean isOver = over(after, total, current.period().limitPct());
        String risk = isOver ? (wasOver ? "持续超限" : "新增超限") : (wasOver ? "解除超限" : "限额内");
        String movement = before.signum() == 0 ? "新增" : after.signum() == 0 ? "退出"
            : after.compareTo(before) > 0 ? "市值增加" : after.compareTo(before) < 0 ? "市值减少" : "市值不变";
        BigDecimal deltaPoints = percent(delta, priorTotal.multiply(total));
        var change = new Change(code, movement, before.toPlainString(), after.toPlainString(),
            after.subtract(before).toPlainString(), percent(before, priorTotal).toPlainString(),
            percent(after, total).toPlainString(), deltaPoints.toPlainString(), risk, isOver,
            over(after, total, previous.period().limitPct()));
        return new RankedChange(change, deltaPoints.abs());
    }

    /** 按原始金额交叉相乘，等于限额时不算超限。 */
    public static boolean over(BigDecimal value, BigDecimal total, BigDecimal limit) {
        return value.movePointRight(2).compareTo(total.multiply(limit)) > 0;
    }

    private static BigDecimal percent(BigDecimal value, BigDecimal total) {
        return value.movePointRight(2).divide(total, 4, RoundingMode.HALF_UP);
    }

    /** 按展示到四位小数的权重差绝对值排序，避免比较时反复解析文本。 */
    private record RankedChange(Change change, BigDecimal absoluteDelta) {
    }

    /** 接近限额时不能把非零偏差展示成零，保留四位小数以外的首位有效数字。 */
    public static String gap(BigDecimal value, Period period) {
        BigDecimal total = period.total();
        BigDecimal numerator = value.movePointRight(2).subtract(total.multiply(period.limitPct()));
        BigDecimal rounded = numerator.divide(total, 4, RoundingMode.HALF_UP);
        if (rounded.signum() == 0 && numerator.signum() != 0) {
            return numerator.divide(total, new java.math.MathContext(4, RoundingMode.HALF_UP)).toPlainString();
        }
        return rounded.toPlainString();
    }

    /** 客户端只指定两份报告和一只证券。 */
    public record Focus(UUID runId, UUID baselineId, String instrument) {
        public Focus {
            if (runId == null || baselineId == null || instrument == null || !instrument.matches("[A-Z0-9._-]{1,32}")) {
                throw Problem.bad("INVALID_RESEARCH_FOCUS");
            }
        }
    }

    /** 全量持仓只在计算时使用，不进入研究上下文和历史消息。 */
    private record Valuation(Period period, Map<String, BigDecimal> positions) {
    }

    /** 单期估值来源，百分比和总额以十进制字符串交付。 */
    public record Period(UUID runId, UUID snapshotId, String status, String portfolio, String asOf, String currency,
                         String sourceRef, String policyRef, @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal limitPct,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal total) {
    }

    /** 候选基准包含来源，便于区分同日重报。 */
    public record Baseline(UUID runId, String asOf, String sourceRef) {
    }

    /** 市值变动、权重差（百分点）与各期限额下的判定。 */
    public record Change(String instrument, String movement, String previousValue, String currentValue,
                         String deltaValue, String previousWeight, String currentWeight, String deltaPoints,
                         String risk, boolean exceedsLimit, boolean exceedsPreviousLimit) {
    }

    /** 跨期变动列表，首次估值允许没有历史基准。 */
    public record Comparison(List<Baseline> options, Period previous, Period current, List<Change> changes) {
    }

    /** 限定到单只证券的本轮取证结果。 */
    public record Selection(Period previous, Period current, Change change) {
    }
}
