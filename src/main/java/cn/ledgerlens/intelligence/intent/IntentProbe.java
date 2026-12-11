package cn.ledgerlens.intelligence.intent;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.ops.AssetProbe;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 对意图配置的草稿执行试匹配，供运营人员核对路由结果。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
class IntentProbe implements AssetProbe {
    public String type() {
        return "INTENT";
    }

    public JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input) {
        String q = input.path("question").asText(input.path("text").asText(""));
        if (q.isBlank()) {
            throw Data.bad("PREVIEW_QUESTION_REQUIRED");
        }
        return Data.JSON.valueToTree(IntentPipeline.route(draft, q, Map.of(), (a, b) -> ""));
    }
}
