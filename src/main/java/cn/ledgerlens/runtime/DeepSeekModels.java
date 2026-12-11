package cn.ledgerlens.runtime;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekModelProvider;
import org.springframework.core.env.Environment;

/**
 * 持仓检查与研究助手共用同一个提供方。DeepSeek 的专用消息格式由 AgentScope 扩展处理。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class DeepSeekModels {
    private static final String DEFAULT_MODEL = "deepseek-flash";

    private DeepSeekModels() {}

    public static boolean enabled(Environment env) {
        String origin = env.getProperty("ledger.model-origin", "");
        return env.matchesProfiles("deepseek") || origin.isBlank() || isOfficialGateway(origin);
    }

    private static boolean isOfficialGateway(String origin) {
        return origin.matches("(?i)https://api\\.deepseek\\.com(?::443)?(?:/v1)?/?");
    }

    public static Model create(Environment env, String requestedModel, GenerateOptions options, boolean stream) {
        String key = env.getProperty("ledger.deepseek.api-key", env.getProperty("DEEPSEEK_API_KEY", "")).trim();
        boolean legacyGateway = isOfficialGateway(env.getProperty("ledger.model-origin", ""));
        if (key.isEmpty() && legacyGateway) {
            key = env.getProperty("ledger.model-key", "").trim();
        }
        if (key.isEmpty()) {
            throw new IllegalStateException("DeepSeek requires DEEPSEEK_API_KEY");
        }
        String name = requestedModel;
        if (name == null || name.isBlank()) {
            String legacyName = legacyGateway ? env.getProperty("ledger.model-name", "") : "";
            name = env.getProperty("DEEPSEEK_MODEL", "");
            if (name.isBlank()) {
                name = legacyName.isBlank() ? env.getProperty("ledger.deepseek.model", DEFAULT_MODEL) : legacyName;
            }
        }
        if (name.isBlank() || name.length() > 120) {
            throw new IllegalArgumentException("Invalid DeepSeek model name");
        }
        return connect(DeepSeekModelProvider.DEFAULT_BASE_URL, name, key, options, stream);
    }

    static Model connect(String origin, String name, String key, GenerateOptions options, boolean stream) {
        // 对工具分派关闭深度思考，额度留给结构化参数和答复。业务代码不拼供应商的 HTTP 消息。
        var context = ModelCreationContext.builder()
            .baseUrl(origin)
            .endpointPath("/chat/completions")
            .apiKey(key)
            .stream(stream)
            .enableThinking(false)
            .component(GenerateOptions.class, options)
            .build();
        return new DeepSeekModelProvider().create("deepseek:" + name, context);
    }
}
