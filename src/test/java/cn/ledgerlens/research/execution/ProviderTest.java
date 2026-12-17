package cn.ledgerlens.research.execution;

import cn.ledgerlens.bootstrap.ModelConfig;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

/**
 * 通过本地模型服务核对 AgentScope 的请求路径，以及模型返回的工具调用如何进入报告。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
class ProviderTest {
    @Test void sdkUsesConfiguredPathAndOnlyPublishesToolEvidence() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var payload = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        var count = new AtomicInteger();
        server.createContext("/gateway/chat", exchange -> {
            count.incrementAndGet();
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = """
                    {"id":"test","object":"chat.completion","created":1700000000,"model":"test-route",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"未经核实的模型文字",
                    "tool_calls":[{"id":"call1","type":"function","function":{"name":"concentration_check","arguments":"{}"}}]},
                    "finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,reply.length);
            try (var body = exchange.getResponseBody()) { body.write(reply); }
        });
        server.start();
        try {
            URI origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var model = ModelConfig.chatModel(origin,"/gateway/chat","test-route","fixture-key");
            var out = AgentTest.engine(model).execute(AgentTest.question("查集中度"));
            assertThat(out.state()).isEqualTo("DRAFT");
            assertThat(out.report().concentration().limitPct()).isEqualByComparingTo("30");
            assertThat(out.report().message()).isNull();
            assertThat(count.get()).isEqualTo(1);
            assertThat(auth.get()).isEqualTo("Bearer fixture-key");
            assertThat(payload.get()).doesNotContain("NAV-001","300.04","LIMIT-V1");
            var names = new ArrayList<String>();
            for (JsonNode tool : new ObjectMapper().readTree(payload.get()).path("tools")) {
                names.add(tool.at("/function/name").asText());
            }
            assertThat(names).containsExactlyInAnyOrder("portfolio_overview","concentration_check","clarify");
        } finally { server.stop(0); }
    }
}
