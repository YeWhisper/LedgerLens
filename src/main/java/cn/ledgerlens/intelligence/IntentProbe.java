package cn.ledgerlens.intelligence;

import cn.ledgerlens.ops.AssetProbe;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
class IntentProbe implements AssetProbe {
    public String type() {
        return "INTENT";
    }

    public JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input) {
        String q = input.path("question").asText(input.path("text").asText(""));
        if (q.isBlank())
            throw Data.bad("PREVIEW_QUESTION_REQUIRED");
        return Data.JSON.valueToTree(IntentPipeline.route(draft, q, Map.of(), (a, b) -> ""));
    }
}
