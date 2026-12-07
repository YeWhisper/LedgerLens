package cn.ledgerlens.intelligence;

import java.util.Map;

/**
 * 新的 Java 业务技能以 Spring Bean 注册，配置只引用 handler 名称。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public interface JavaSkill {
    String name();

    String execute(IntelligenceService.Caller caller, String question, Map<String, String> entities,
        Map<String, Object> arguments);
}
