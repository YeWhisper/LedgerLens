package cn.ledgerlens.intelligence;

import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

/** 教学回单保留金额精度。实际资金系统可通过受信工具接入，并按传入的幂等键查重。 */
@Component
class HITLTool implements JavaSkill {
    public String name() {
        return "sensitive_transfer";
    }

    public String execute(Caller caller, String question, Map<String, String> entities, Map<String, Object> args) {
        if (!caller.scopes().contains("transfer"))
            throw new IllegalArgumentException("TRANSFER_SCOPE_REQUIRED");
        if (!Set.of("amount", "currency", "counterparty").equals(args.keySet()) || !(args.get(
            "amount") instanceof Number n) || !(args.get("currency") instanceof String currency) || !Set.of("CNY",
            "USD").contains(currency) || !(args.get(
            "counterparty") instanceof String party) || party.isBlank() || party.length() > 80)
            throw new IllegalArgumentException("TRANSFER_FIELDS_INVALID");
        BigDecimal amount = new BigDecimal(n.toString());
        if (amount.signum() <= 0 || amount.compareTo(new BigDecimal("1000000000000")) > 0 || amount.stripTrailingZeros()
            .scale() > 2)
            throw new IllegalArgumentException("TRANSFER_AMOUNT_INVALID");
        return "模拟转账已复核，收款方 " + party + "，金额 " + amount.toPlainString() + " " + currency + "。";
    }
}
