package cn.ledgerlens.intelligence.skill;

import cn.ledgerlens.intelligence.Data;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.intelligence.JavaSkill;

import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 将本轮问题与已提取的实体整理成结构化的技能结果。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public final class EntitySummary implements JavaSkill {
    public String name() {
        return "entity_summary";
    }

    public String execute(IntelligenceService.Caller caller, String question, Map<String, String> entities,
        Map<String, Object> arguments) {
        return Data.json(Map.of("entities", entities, "query", question));
    }
}
