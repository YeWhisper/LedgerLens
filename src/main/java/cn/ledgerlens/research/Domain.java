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

public final class Domain {
    private Domain() {
    }

    static BigDecimal total(Snapshot snapshot) {
        return snapshot.positions.stream().map(Position::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static Risk concentration(Snapshot snapshot) {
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

    enum Workflow {REVIEW_PACKET, HOLDINGS_REVIEW}

    enum Decision {APPROVE, REJECT}

    record Actor(String tenant, String subject, boolean reviewer) {
    }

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

        void validateBusinessRules() {
            try {
                Currency.getInstance(currency);
            } catch (IllegalArgumentException e) {
                throw Problem.bad("UNKNOWN_CURRENCY");
            }
            if (positions.stream().map(Position::instrument).distinct().count() != positions.size()) {
                throw Problem.bad("DUPLICATE_INSTRUMENT");
            }
        }
    }

    record Question(UUID snapshotId, UUID previousRunId, @NotBlank @Size(max = 1500) String question,
                    Workflow workflow) {
        Question(UUID snapshotId, UUID previousRunId, String question) {
            this(snapshotId, previousRunId, question, null);
        }

        void validateContext() {
            if ((snapshotId == null) == (previousRunId == null))
                throw Problem.bad("CHOOSE_ONE_CONTEXT");
        }
    }

    record Review(@NotNull Decision decision, @NotBlank @Size(max = 300) String reason) {
    }

    public record Exposure(String instrument, BigDecimal marketValue, BigDecimal weightPct, boolean exceedsLimit) {
    }

    public record Risk(BigDecimal limitPct, String policyRef, List<Exposure> exposures) {
    }

    public record Overview(BigDecimal totalMarketValue, int instruments) {
    }

    record Report(UUID snapshotId, String portfolio, LocalDate asOf, String currency, String sourceRef,
                  Overview overview, Risk concentration, String message) {
    }
}
