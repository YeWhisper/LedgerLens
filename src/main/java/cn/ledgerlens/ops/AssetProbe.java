package cn.ledgerlens.ops;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 在隔离状态中试跑指定版本；实现方不写正式业务记忆，不调用有副作用的工具。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public interface AssetProbe {
    String type();

    JsonNode preview(String tenant, String subject, String key, JsonNode draft, JsonNode input);
}
