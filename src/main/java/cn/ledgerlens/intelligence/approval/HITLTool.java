package cn.ledgerlens.intelligence.approval;

import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import cn.ledgerlens.intelligence.JavaSkill;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 校验转账演示技能的授权、金额和交易对手，生成供复核的回单。
 * 教学回单保留金额精度。实际资金系统可通过受信工具接入，并按传入的幂等键查重。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
class HITLTool implements JavaSkill {
    public String name() {
        return "sensitive_transfer";
    }

    public String execute(Caller caller, String question, Map<String, String> entities, Map<String, Object> args) {
        if (!caller.scopes().contains("transfer")) {
            throw new IllegalArgumentException("TRANSFER_SCOPE_REQUIRED");
        }
        if (!Set.of("amount", "currency", "counterparty").equals(args.keySet()) || !(args.get(
            "amount") instanceof Number n) || !(args.get("currency") instanceof String currency) || !Set.of("CNY",
            "USD").contains(currency) || !(args.get(
            "counterparty") instanceof String party) || party.isBlank() || party.length() > 80) {
            throw new IllegalArgumentException("TRANSFER_FIELDS_INVALID");
        }
        BigDecimal amount = new BigDecimal(n.toString());
        if (amount.signum() <= 0 || amount.compareTo(new BigDecimal("1000000000000")) > 0 || amount.stripTrailingZeros()
            .scale() > 2) {
            throw new IllegalArgumentException("TRANSFER_AMOUNT_INVALID");
        }
        return "模拟转账已复核，收款方 " + party + "，金额 " + amount.toPlainString() + " " + currency + "。";
    }
}
