package cn.ledgerlens.intelligence;

import org.springframework.stereotype.Component;

import java.util.Map;

@Component
final class EntitySummary implements JavaSkill {
    public String name() {
        return "entity_summary";
    }

    public String execute(IntelligenceService.Caller caller, String question, Map<String, String> entities,
        Map<String, Object> arguments) {
        return Data.json(Map.of("entities", entities, "query", question));
    }
}
