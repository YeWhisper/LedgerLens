package cn.ledgerlens.gateway;

import cn.ledgerlens.testing.HttpFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** 用独立账号目录和数据库模式核对已订阅事件流的会话撤销。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"demo", "accounts"})
@DirtiesContext
@Timeout(45)
class AccountStreamIT {
    private static final String SCHEMA = "stream_" + UUID.randomUUID().toString().replace("-", "");
    @TempDir static Path directory;
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired GatewayController gateway;
    @Autowired JwtDecoder decoder;
    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String url = HttpFixture.env("URL");
        registry.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> HttpFixture.env("USER"));
        registry.add("spring.datasource.password", () -> HttpFixture.env("PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("ledger.accounts.directory", directory::toString);
    }

    @AfterAll
    static void cleanup() throws Exception {
        try (var conn = DriverManager.getConnection(HttpFixture.env("URL"), HttpFixture.env("USER"),
                HttpFixture.env("PASSWORD")); var statement = conn.createStatement()) {
            statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        }
    }

    @Test
    void passwordChangeStopsOtherDeviceAndRejectsReconnect() throws Exception {
        String password = Files.readString(directory.resolve("analyst.password"));
        String first = login("analyst", password);
        String second = login("analyst", password);
        UUID run = pausedRun("analyst");
        String path = "/v2/runs/" + run + "/events";
        var stream = http.send(request(path, first).build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        String replacement = UUID.randomUUID().toString();
        try (var lines = stream.body()) {
            var events = lines.filter(line -> line.startsWith("data:")).iterator();
            assertThat(events.next()).contains("RUN_STARTED");
            var change = request("/v1/session/password", second).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(
                    Map.of("currentPassword", password, "newPassword", replacement))));
            assertThat(http.send(change.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            finish(run);
            assertThat(events.hasNext()).isFalse();
        }
        assertReplayAccess(path, first, login("analyst", replacement));
    }

    @Test
    void logoutClosesIdleStreamButKeepsOtherSession() throws Exception {
        String password = Files.readString(directory.resolve("operator.password"));
        String first = login("operator", password);
        String second = login("operator", password);
        UUID run = pausedRun("operator");
        String path = "/v2/runs/" + run + "/events";
        var stream = http.send(request(path, first).build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        try (var lines = stream.body()) {
            var events = lines.filter(line -> line.startsWith("data:")).iterator();
            assertThat(events.next()).contains("RUN_STARTED");
            var logout = request("/v1/session/logout", first).POST(HttpRequest.BodyPublishers.noBody());
            assertThat(http.send(logout.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            // 即使一直没有新帧，取页时仍须发现撤销并释放连接。
            assertThat(events.hasNext()).isFalse();
        }
        finish(run);
        assertReplayAccess(path, first, second);
    }

    @Test
    void externalRevocationBetweenFramesStopsAnAlreadyLoadedPage() throws Exception {
        String password = Files.readString(directory.resolve("reviewer.password"));
        var token = decoder.decode(login("reviewer", password));
        UUID run = pausedRun("reviewer");
        finish(run);
        var delivered = gateway.events(new JwtAuthenticationToken(token), run, 0)
            .map(frame -> frame.data().path("type").asText())
            .doOnNext(type -> {
                if ("RUN_STARTED".equals(type)) {
                    // 模拟其他实例提交撤销，不经过本实例的账号服务或事件通知。
                    assertThat(db.update("DELETE FROM workbench_session WHERE session_id = ?", token.getId())).isOne();
                }
            }).collectList().block(Duration.ofSeconds(5));
        assertThat(delivered).containsExactly("RUN_STARTED");
    }

    private HttpRequest.Builder request(String path, String token) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
        return token == null ? builder : builder.header("Authorization", "Bearer " + token);
    }

    private void assertReplayAccess(String path, String revoked, String valid) throws Exception {
        var rejected = http.send(request(path, revoked).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(rejected.statusCode()).isEqualTo(401);
        var replay = http.send(request(path, valid).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).contains("later-content", "RUN_FINISHED");
    }

    private String login(String username, String password) throws Exception {
        var request = request("/v1/session/login", null).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(
                Map.of("username", username, "password", password))));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).required("access_token").asText();
    }

    private UUID pausedRun(String owner) {
        UUID thread = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        db.update("INSERT INTO gw_thread(id, tenant, owner_id, title) VALUES (?, 'local-desk', ?, 'test')", thread, owner);
        db.update("""
            INSERT INTO gw_run(id, thread_id, tenant, owner_id, fingerprint, payload, scopes, plan, state)
            VALUES (?, ?, 'local-desk', ?, repeat('x', 64), '{}', '[]', '{}', 'PAUSED')
            """, run, thread, owner);
        db.update("INSERT INTO gw_event(run_id, event) VALUES (?, '{\"type\":\"RUN_STARTED\"}')", run);
        return run;
    }

    private void finish(UUID run) {
        db.update("""
            INSERT INTO gw_event(run_id, event) VALUES
            (?, '{"type":"TEXT_MESSAGE_CONTENT","delta":"later-content"}'), (?, '{"type":"RUN_FINISHED"}')
            """, run, run);
    }
}
