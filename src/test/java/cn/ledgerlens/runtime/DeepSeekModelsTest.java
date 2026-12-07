package cn.ledgerlens.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

/**
 * 核对专线模型与 DeepSeek 官方接口的凭据隔离。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class DeepSeekModelsTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void providerSendsToolsAndReadsDeepSeekResponses(boolean stream) throws Exception {
        var request = new AtomicReference<JsonNode>();
        var auth = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            request.set(new ObjectMapper().readTree(exchange.getRequestBody()));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String reply = stream ? """
                data: {"id":"c1","object":"chat.completion.chunk","model":"deepseek-flash","choices":[{"index":0,"delta":{"role":"assistant","content":"已检查"},"finish_reason":null}]}

                data: {"id":"c1","object":"chat.completion.chunk","model":"deepseek-flash","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                data: [DONE]

                """ : """
                {"id":"c1","object":"chat.completion","model":"deepseek-flash","choices":[{"index":0,
                 "message":{"role":"assistant","content":null,"tool_calls":[{"id":"call1","type":"function",
                 "function":{"name":"concentration_check","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
                """;
            byte[] body = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var options = GenerateOptions.builder().maxTokens(256).build();
            var model = DeepSeekModels.connect("http://127.0.0.1:" + server.getAddress().getPort(),
                "deepseek-flash", "fixture-key", options, stream);
            var tool = ToolSchema.builder().name("concentration_check").description("检查集中度")
                .parameters(Map.of("type", "object", "properties", Map.of())).build();
            var blocks = model.stream(List.<Msg>of(new UserMessage("检查集中度")), List.of(tool), null)
                .flatMapIterable(ChatResponse::getContent).collectList().block(Duration.ofSeconds(8));
            assertThat(auth.get()).isEqualTo("Bearer fixture-key");
            assertThat(request.get().at("/model").asText()).isEqualTo("deepseek-flash");
            assertThat(request.get().at("/thinking/type").asText()).isEqualTo("disabled");
            assertThat(request.get().at("/stream").asBoolean()).isEqualTo(stream);
            assertThat(request.get().at("/tools/0/function/name").asText()).isEqualTo("concentration_check");
            if (stream) {
                assertThat(blocks).anyMatch(b -> b instanceof TextBlock t && t.getText().contains("已检查"));
            } else {
                assertThat(blocks).anyMatch(b -> b instanceof ToolUseBlock t && t.getName().equals("concentration_check"));
            }
        } finally { server.stop(0); }
    }

    @Test void privateGatewayCredentialsAreNeverReusedForOfficialDeepSeek() {
        var env = new MockEnvironment().withProperty("ledger.model-origin","https://gateway.internal")
            .withProperty("ledger.model-key","private-fixture");
        assertThat(DeepSeekModels.enabled(env)).isFalse();
        env.setActiveProfiles("demo","deepseek");
        assertThat(DeepSeekModels.enabled(env)).isTrue();
        assertThatThrownBy(() -> DeepSeekModels.create(env, null, GenerateOptions.builder().build(), false))
            .hasMessageContaining("DEEPSEEK_API_KEY");
    }
}
