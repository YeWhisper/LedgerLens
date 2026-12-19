package cn.ledgerlens.gateway.execution;

import cn.ledgerlens.flow.FlowEngine;
import cn.ledgerlens.flow.FlowStore;
import cn.ledgerlens.flow.FlowTypes;
import cn.ledgerlens.flow.TodoTools;
import cn.ledgerlens.intelligence.IntelligenceService;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.testing.HttpFixture;
import io.agentscope.core.middleware.MiddlewareBase;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/** 在独立数据库模式中控制两个网关执行者的领取时序，保留真实流程心跳、事务和检查点。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
@DirtiesContext
class GatewayLeaseIT {
    private static final String SCHEMA = "lease_" + UUID.randomUUID().toString().replace("-", "");
    private static final IntelligenceService.Result ANSWER = new IntelligenceService.Result(
        "完成", "检查", "assistant", List.of(), Map.of(), List.of(), "核对风险", "");
    private final Identity user = new Identity("bank-a", "alice", Set.of("research"));
    private final UUID id = UUID.randomUUID();
    @Autowired private JdbcTemplate db;
    @Autowired private PlatformStore store;
    @Autowired private PlatformWorker first;
    @Autowired private FlowStore flows;
    @Autowired private AutowireCapableBeanFactory beans;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private IntelligenceService intelligence;
    private PlatformWorker second;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry properties) throws Exception {
        String url = HttpFixture.env("URL");
        properties.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        properties.add("spring.datasource.username", () -> HttpFixture.env("USER"));
        properties.add("spring.datasource.password", () -> HttpFixture.env("PASSWORD"));
        properties.add("spring.flyway.schemas", () -> SCHEMA);
        properties.add("ledger.issuer", () -> HttpFixture.ISSUER);
        String key = Base64.getEncoder().encodeToString(HttpFixture.KEY.toRSAPublicKey().getEncoded());
        properties.add("ledger.demo-public-key", () -> key);
    }

    @AfterAll
    static void cleanup() throws Exception {
        try (var connection = DriverManager.getConnection(HttpFixture.env("URL"), HttpFixture.env("USER"),
            HttpFixture.env("PASSWORD")); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @BeforeEach
    void submit() {
        second = beans.createBean(PlatformWorker.class);
        store.submit(user, new PlatformInput.Request(null, id, "核对风险", null, "todo", List.of(), List.of(), null, null));
    }

    @AfterEach
    void stop() {
        second.stop();
        db.update("UPDATE gw_run SET state = 'FAILED' WHERE id = ? AND state IN ('QUEUED','RUNNING')", id);
    }

    @Test
    void liveFlowRenewsGatewayWhenOnlyGatewaySchedulerStops() {
        var job = store.claim().orElseThrow();
        agent().thenAnswer(call -> {
            call.getArgument(8, TodoTools.class).append("只执行一次");
            db.update("UPDATE gw_run SET lease_until = clock_timestamp() + interval '25 seconds' WHERE id = ?", id);
            await().atMost(Duration.ofSeconds(18)).until(() -> db.queryForObject(
                "SELECT lease_until > clock_timestamp() + interval '60 seconds' FROM gw_run WHERE id = ?", Boolean.class, id));
            second.poll();
            return ANSWER;
        });
        first.run(job);
        assertDoneOnce();
        assertThat(db.queryForObject("SELECT count(*) FROM flow_todo WHERE run_id = ?", Integer.class, id)).isOne();
    }

    @Test
    void expiredGatewayCannotWriteToolsOrCheckpointsWhileFlowTokenIsLive() {
        var job = store.claim().orElseThrow();
        agent().thenAnswer(call -> {
            expire();
            call.getArgument(8, TodoTools.class).append("过期写入");
            return ANSWER;
        }).thenReturn(ANSWER);
        first.run(job);
        assertThat(db.queryForObject("SELECT count(*) FROM flow_todo WHERE run_id = ?", Integer.class, id)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM flow_checkpoint WHERE run_id = ? AND reply IS NOT NULL",
            Integer.class, id)).isZero();
        assertThat(store.renew(job)).isFalse();
        assertThat(store.claim()).isEmpty();
        db.update("UPDATE flow_instance SET lease_until = clock_timestamp() WHERE id = ?", id);
        var next = store.claim().orElseThrow();
        assertThat(next.attempt()).isEqualTo(job.attempt());
        assertThat(next.resumeEpoch()).isGreaterThan(job.resumeEpoch());
        assertThat(store.renew(job)).isFalse();
        store.finish(job, "SUCCEEDED", "旧结果");
        store.retry(job);
        store.emit(job, "STALE", Map.of());
        assertThat(events("STALE")).isZero();
        second.run(next);
        assertDoneOnce();
    }

    @Test
    void staleMiddlewareCannotStartAnotherTool() {
        var job = store.claim().orElseThrow();
        var middleware = new AtomicReference<MiddlewareBase>();
        agent().thenAnswer(call -> {
            middleware.set(call.getArgument(9, MiddlewareBase.class));
            expire();
            return ANSWER;
        });
        first.run(job);
        assertThat(middleware.get()).isNotNull();
        assertThatThrownBy(() -> middleware.get().onActing(null, null, null, ignored -> {
            throw new AssertionError("已失去执行权，不能调用工具");
        }).blockLast()).isInstanceOf(RuntimeException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM flow_checkpoint WHERE run_id = ? AND reply IS NOT NULL",
            Integer.class, id)).isZero();
        assertThat(events("RUN_FINISHED")).isZero();
    }

    @Test
    void competingFlowDoesNotExhaustRetriesAndCompletedResultIsReplayed() {
        var job = store.claim().orElseThrow();
        var context = new FlowTypes.Context(id, user.tenant(), user.user(), job.input().question());
        try (var other = new FlowEngine(flows, List.of(), List.of())) {
            other.execute(context, job.plan(), call -> {
                other.todoTools(call).append("只执行一次");
                // 模拟领取后才发现流程被另一实例占用，然后反复触发接管。
                second.run(job);
                assertThat(store.state(user, id).status()).isEqualTo("QUEUED");
                assertThat(db.queryForObject("SELECT available_at > clock_timestamp() FROM gw_run WHERE id = ?",
                    Boolean.class, id)).isTrue();
                for (int i = 0; i < 5; i++) {
                    ready();
                    assertThat(store.claim()).isEmpty();
                }
                return new FlowTypes.Reply("完成", null, false);
            });
        }
        assertThat(events("RUN_ERROR")).isZero();
        ready();
        var replay = store.claim().orElseThrow();
        assertThat(replay.attempt()).isOne();
        assertThat(store.renew(job)).isFalse();
        second.run(replay);
        verifyNoInteractions(intelligence);
        assertDoneOnce();
        assertThat(db.queryForObject("SELECT attempts FROM flow_checkpoint WHERE run_id = ?", Integer.class, id)).isOne();
    }

    @Test
    void finalAttemptReplaysSucceededFlowEvenWhenGatewayWriteFailed() {
        for (int i = 0; i < 2; i++) {
            store.retry(store.claim().orElseThrow());
            ready();
        }
        var job = store.claim().orElseThrow();
        var context = new FlowTypes.Context(id, user.tenant(), user.user(), job.input().question());
        try (var other = new FlowEngine(flows, List.of(), List.of())) {
            other.execute(context, job.plan(), call -> new FlowTypes.Reply("完成", null, false));
        }
        // 模拟网关终态事务回滚，不能把已经成功的流程改判为失败。
        store.retry(job);
        ready();
        for (int i = 0; i < 5; i++) {
            var takeover = store.claim().orElseThrow();
            assertThat(takeover.attempt()).isEqualTo(3);
            assertThat(store.renew(job)).isFalse();
            expire();
        }
        second.run(store.claim().orElseThrow());
        verifyNoInteractions(intelligence);
        assertDoneOnce();
    }

    @Test
    void businessFailuresStillStopAfterThreeAttempts() {
        agent().thenThrow(new IllegalStateException("MODEL_FAILURE"));
        for (int attempt = 1; attempt <= 3; attempt++) {
            ready();
            var job = store.claim().orElseThrow();
            assertThat(job.attempt()).isEqualTo(attempt);
            first.run(job);
        }
        assertThat(store.state(user, id).status()).isEqualTo("FAILED");
        assertThat(events("RUN_ERROR")).isOne();
        assertThat(events("RUN_FINISHED")).isZero();
    }

    private OngoingStubbing<IntelligenceService.Result> agent() {
        return when(intelligence.converse(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()));
    }

    private void expire() {
        db.update("UPDATE gw_run SET lease_until = clock_timestamp() WHERE id = ?", id);
    }

    private void ready() {
        db.update("UPDATE gw_run SET available_at = clock_timestamp() WHERE id = ?", id);
    }

    private int events(String type) {
        return db.queryForObject("SELECT count(*) FROM gw_event WHERE run_id = ? AND event->>'type' = ?", Integer.class, id, type);
    }

    private void assertDoneOnce() {
        assertThat(store.state(user, id).status()).isEqualTo("DONE");
        assertThat(store.state(user, id).text()).isEqualTo("完成");
        assertThat(db.queryForObject("SELECT status FROM flow_instance WHERE id = ?", String.class, id)).isEqualTo("SUCCEEDED");
        assertThat(events("RUN_FINISHED")).isOne();
        assertThat(events("RUN_ERROR")).isZero();
    }
}
