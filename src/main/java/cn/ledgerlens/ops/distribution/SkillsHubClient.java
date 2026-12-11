package cn.ledgerlens.ops.distribution;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.ops.asset.AssetService;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 从受信的远端技能目录按租户同步已发布版本，通过 ETag 跳过内容相同的响应。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
@ConditionalOnProperty(name = "ledger.ops.hub-enabled", havingValue = "true")
class SkillsHubClient {
    private final Object refreshLock = new Object();
    private final HttpClient http;
    private final AssetService service;
    private final ObjectMapper json;
    private final URI uri;
    private final String token;
    private final String tenant;
    private String etag;

    @Autowired
    SkillsHubClient(AssetService service, ObjectMapper json, @Value("${ledger.ops.hub-url}") URI uri,
        @Value("${ledger.ops.hub-token}") String token, @Value("${ledger.ops.hub-tenant}") String tenant) {
        this(service, json, uri, token, tenant,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    SkillsHubClient(AssetService service, ObjectMapper json, URI uri, String token, String tenant, HttpClient http) {
        if (!"https".equals(
            uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || token.isBlank() || tenant.isBlank()) {
            throw new IllegalArgumentException("Invalid SkillsHub deployment settings");
        }
        this.service = service;
        this.json = json;
        this.uri = uri;
        this.token = token;
        this.tenant = tenant;
        this.http = http;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void bootstrap() {
        refresh();
    }

    @Scheduled(initialDelayString = "${ledger.ops.hub-poll-ms:30000}",
        fixedDelayString = "${ledger.ops.hub-poll-ms:30000}")
    void refresh() {
        synchronized (refreshLock) {
            var builder =
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + token).GET();
            if (etag != null) {
                builder.header("If-None-Match", etag);
            }
            try {
                HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (var in = response.body()) {
                    if (response.statusCode() == 304) {
                        return;
                    }
                    if (response.statusCode() != 200) {
                        throw new IOException("Unexpected upstream status");
                    }
                    byte[] body = in.readNBytes(1_048_577);
                    if (body.length > 1_048_576) {
                        throw new IOException("Oversize manifest");
                    }
                    var manifest = json.readTree(body);
                    if (!tenant.equals(manifest.path("tenant").asText()) || !manifest.path("skills").isObject()) {
                        throw new IOException("Invalid manifest");
                    }
                    var skills = new TreeMap<String, JsonNode>();
                    manifest.path("skills").properties().forEach(e -> skills.put(e.getKey(), e.getValue()));
                    service.applyHub(tenant, skills);
                    etag = response.headers().firstValue("ETag").orElse(null);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                FailureLog.warn(SkillsHubClient.class, e, "SkillsHub refresh interrupted");
            } catch (Exception e) {
                FailureLog.warn(SkillsHubClient.class, e, "SkillsHub refresh failed, using the last published catalog");
            }
        }
    }
}
