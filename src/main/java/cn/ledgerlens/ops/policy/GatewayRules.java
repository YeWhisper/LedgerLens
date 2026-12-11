package cn.ledgerlens.ops.policy;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 根据已发布的网关规则为输入评分，并决定本次请求的处理动作。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class GatewayRules {
    private GatewayRules() {
    }

    public static Decision evaluate(JsonNode config, String subject, String text) {
        for (JsonNode allowed : config.path("allowSubjects")) {
            if (subject.equals(allowed.asText())) {
                return new Decision("pass", 0, List.of());
            }
        }
        int total = 0;
        var matched = new ArrayList<String>();
        String content = text.toLowerCase(Locale.ROOT);
        for (JsonNode rule : config.path("rules")) {
            String pattern = rule.path("contains").asText("");
            if (!pattern.isBlank() && content.contains(pattern.toLowerCase(Locale.ROOT))) {
                total += rule.path("score").asInt();
                matched.add(rule.path("id").asText("rule-" + matched.size()));
            }
        }
        String action = total >= config.path("blockAt").asInt(80) ? "block"
            : total >= config.path("warnAt").asInt(30) ? "warn" : "pass";
        return new Decision(action, total, List.copyOf(matched));
    }

    /**
     * 保存网关规则的最终动作、累计分数和命中项。
     */
    public record Decision(String action, int score, List<String> matches) {
    }
}
