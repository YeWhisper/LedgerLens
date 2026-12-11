package cn.ledgerlens.observability;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.List;

/**
 * 为一次智能体执行提供中间件。实现方可按智能体名称和本次生效的资产配置选择扩展。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@FunctionalInterface
public interface AgentMiddlewareProvider {
    /**
     * @param agentName 已通过授权的智能体名称
     * @param settings 当前智能体的观测配置
     * @return 按注册顺序装配的中间件
     */
    List<MiddlewareBase> middlewareFor(String agentName, JsonNode settings);
}
