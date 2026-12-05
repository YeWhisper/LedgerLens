package cn.ledgerlens.bootstrap;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.*;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Configuration
public class ModelConfig {
    public static Model chatModel(URI origin, String path, String name, String key) {
        var limits = ExecutionConfig.builder().timeout(Duration.ofSeconds(18)).maxAttempts(1).build();
        return OpenAIChatModel.builder().baseUrl(origin.toString()).endpointPath(path).modelName(name).apiKey(key)
            .stream(false).generateOptions(GenerateOptions.builder().maxTokens(256).executionConfig(limits).build())
            .build();
    }

    @Bean
    @Profile("!demo")
    Model provider(@Value("${ledger.model-origin}") URI origin, @Value("${ledger.model-path}") String path,
        @Value("${ledger.model-name}") String name, @Value("${ledger.model-key}") String key) {
        if (!"https".equals(
            origin.getScheme()) || origin.getHost() == null || origin.getUserInfo() != null || !path.startsWith(
            "/") || name.isBlank() || name.length() > 120 || key.isBlank()) {
            throw new IllegalArgumentException("Configure HTTPS model origin, endpoint path, model name and secret");
        }
        return chatModel(origin, path, name, key);
    }

    @Bean
    @Profile("demo")
    public Model localModel() {
        return new LearningModel();
    }

    /** 离线课件只替换 Model。工具注册、分派、执行、队列和持久化仍走正式链路。 */
    static final class LearningModel implements Model {
        @Override
        public String getModelName() {
            return "offline-rules-v1";
        }

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            String question =
                messages.stream().filter(m -> m.getRole() == MsgRole.USER).map(Msg::getTextContent).reduce((a, b) -> b)
                    .orElse("");
            var names = new ArrayList<String>();
            if (question.matches("(?s).*(概览|总值|市值|规模|数量).*"))
                names.add("portfolio_overview");
            if (question.matches("(?s).*(集中|权重|超限|越限|占比).*"))
                names.add("concentration_check");
            if (names.isEmpty() || question.matches("(?s).*(下单|买入|卖出|预测).*"))
                names = new ArrayList<>(List.of("clarify"));
            List<ContentBlock> calls = names.stream().map(
                name -> (ContentBlock)ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(name).input(Map.of())
                    .build()).toList();
            return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(calls).build());
        }
    }
}
