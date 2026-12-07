package cn.ledgerlens.observability;

import io.agentscope.core.hook.Hook;

import java.util.List;

/**
 * SPI：按 Agent 名称注入额外生命周期 Hook，默认实现只加入观测，不改变业务权限。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public interface AgentHookProvider {
    List<Hook> hooksFor(String agent);

    default List<Hook> hooksFor(String agent, com.fasterxml.jackson.databind.JsonNode settings) {
        return hooksFor(agent);
    }
}
