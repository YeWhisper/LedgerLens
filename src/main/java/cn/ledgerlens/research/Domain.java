package cn.ledgerlens.research;

import cn.ledgerlens.shared.Problem;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

/**
 * 定义持仓复核使用的估值、限额与报告数据，并按原始金额计算组合风险。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class Domain {
    private Domain() {
    }

    static BigDecimal total(Snapshot snapshot) {
        return snapshot.positions.stream().map(Position::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public static Risk concentration(Snapshot snapshot) {
        BigDecimal total = total(snapshot);
        var exposures = snapshot.positions.stream()
            .sorted(Comparator.comparing(Position::marketValue).reversed().thenComparing(Position::instrument))
            .map(p -> {
                BigDecimal numerator = p.marketValue.movePointRight(2);
                // 先交叉相乘判限，再独立四舍五入展示。30.004% 显示为 30.00% 仍可能越限。
                boolean breach = numerator.compareTo(total.multiply(snapshot.limitPct)) > 0;
                return new Exposure(p.instrument, p.marketValue, numerator.divide(total, 2, RoundingMode.HALF_UP),
                    breach);
            }).toList();
        return new Risk(snapshot.limitPct, snapshot.policyRef, exposures);
    }

    /**
     * 指明任务需要准备复核材料REVIEW_PACKET还是完成持仓检查HOLDINGS_REVIEW。
     */
    public enum Workflow {REVIEW_PACKET, HOLDINGS_REVIEW}

    /**
     * 记录复核员对报告作出的通过或退回决定。
     */
    public enum Decision {APPROVE, REJECT}

    /**
     * 标识投研请求所属租户、操作人及其复核资格。
     */
    public record Actor(String tenant, String subject, boolean reviewer) {
    }

    /**
     * 一笔证券头寸及其在快照估值日的市值。
     */
    public record Position(@NotBlank @Pattern(regexp = "[A-Z0-9._-]{1,32}") String instrument,
                           @NotNull @Positive @Digits(integer = 16, fraction = 2) BigDecimal marketValue) {
    }

    /** 单币种、多头、全量估值快照。现金若计入分母，导入方须显式提供现金头寸。 */
    public record Snapshot(@NotBlank @Size(max = 80) String portfolio, @NotNull @PastOrPresent LocalDate asOf,
                           @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
                           @NotBlank @Size(max = 120) String sourceRef, @NotBlank @Size(max = 80) String policyRef,
                           @NotNull @DecimalMin("0.01") @DecimalMax("100") @Digits(integer = 3,
                               fraction = 2) BigDecimal limitPct,
                           @NotEmpty @Size(max = 200) List<@NotNull @Valid Position> positions) {
        public Overview overview() {
            return new Overview(total(this), positions.size());
        }

        public Risk concentration() {
            return Domain.concentration(this);
        }

        public void validateBusinessRules() {
            try {
                Currency.getInstance(currency);
            } catch (IllegalArgumentException e) {
                throw Problem.bad("UNKNOWN_CURRENCY", e);
            }
            if (positions.stream().map(Position::instrument).distinct().count() != positions.size()) {
                throw Problem.bad("DUPLICATE_INSTRUMENT");
            }
        }
    }

    /**
     * 将问题绑定到一份估值快照或一次既有运行，并指明工作流。
     * @param snapshotId 估值快照的主键
     * @param previousRunId 既有运行的主键，用于从上次结果出发复核。
     * @param question 问题内容，最多1500个字符。
     * @param workflow 工作流，可选值有REVIEW_PACKET和HOLDINGS_REVIEW。
     */
    public record Question(UUID snapshotId, UUID previousRunId, @NotBlank @Size(max = 1500) String question,
                    Workflow workflow) {
        public Question(UUID snapshotId, UUID previousRunId, String question) {
            this(snapshotId, previousRunId, question, null);
        }

        public void validateContext() {
            if ((snapshotId == null) == (previousRunId == null)) {
                throw Problem.bad("CHOOSE_ONE_CONTEXT");
            }
        }
    }

    /**
     * 复核员提交的处理决定和必须留存的理由。
     */
    public record Review(@NotNull Decision decision, @NotBlank @Size(max = 300) String reason) {
    }

    /**
     * 一笔持仓的市值、展示权重和依据原始金额判定的超限结果。
     */
    public record Exposure(String instrument, BigDecimal marketValue, BigDecimal weightPct, boolean exceedsLimit) {
    }

    /**
     * 集中度复核结果，关联制度限额、制度出处和逐项持仓结果。
     */
    public record Risk(BigDecimal limitPct, String policyRef, List<Exposure> exposures) {
    }

    /**
     * 汇总该份估值快照的总市值和持仓数量。
     */
    public record Overview(BigDecimal totalMarketValue, int instruments) {
    }

    /**
     * 将执行结果绑定到估值日、快照来源与制度依据，供后续人工复核。
     */
    public record Report(UUID snapshotId, String portfolio, LocalDate asOf, String currency, String sourceRef,
                  Overview overview, Risk concentration, String message) {
    }
}
