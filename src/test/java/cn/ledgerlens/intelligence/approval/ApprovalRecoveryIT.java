package cn.ledgerlens.intelligence.approval;

import cn.ledgerlens.bootstrap.LedgerPersistence;
import cn.ledgerlens.dispatch.RunSignals;
import cn.ledgerlens.flow.FlowMapper;
import cn.ledgerlens.flow.FlowStore;
import cn.ledgerlens.flow.FlowTypes.Signal;
import cn.ledgerlens.gateway.execution.GatewayMapper;
import cn.ledgerlens.intelligence.IntelligenceService.Attempt;
import cn.ledgerlens.intelligence.IntelligenceService.Caller;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** 在独立 PostgreSQL 模式中核对审批与流程恢复的原子性，不启动定时任务。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApprovalRecoveryIT {
    private final String schema = "approval_it_" + UUID.randomUUID().toString().replace("-", "");
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate db;
    private FlowStore flows;
    private HITLStore approvals;

    @BeforeAll
    void prepare() throws Exception {
        String url = Objects.requireNonNull(System.getenv("IT_DB_URL"));
        var source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            Objects.requireNonNull(System.getenv("IT_DB_USER")), Objects.requireNonNull(System.getenv("IT_DB_PASSWORD")));
        Flyway.configure().dataSource(source).schemas(schema).load().migrate();
        db = new JdbcTemplate(source);
        var session = new SqlSessionTemplate(LedgerPersistence.ledgerSqlSessionFactory(source));
        context.registerBean(FlowMapper.class, () -> session.getMapper(FlowMapper.class));
        context.registerBean(ApprovalMapper.class, () -> session.getMapper(ApprovalMapper.class));
        context.registerBean(TransactionTemplate.class, () -> new TransactionTemplate(new DataSourceTransactionManager(source)));
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        context.register(FlowStore.class, HITLStore.class, RunSignals.class);
        // 按生产监听器的顺序同步更新网关状态，不启动后台消费者。
        var gateway = session.getMapper(GatewayMapper.class);
        context.addApplicationListener(event -> {
            if (event instanceof PayloadApplicationEvent<?> payload && payload.getPayload() instanceof Signal signal) {
                if ("PAUSED".equals(signal.phase())) {
                    gateway.pause(signal.runId());
                } else if ("RESUMED".equals(signal.phase())) {
                    gateway.resume(signal.runId());
                }
            }
        });
        context.refresh();
        flows = context.getBean(FlowStore.class);
        approvals = context.getBean(HITLStore.class);
    }

    @AfterAll
    void close() {
        context.close();
        if (db != null) {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @AfterEach
    void clearRequests() {
        db.execute("TRUNCATE flow_instance, gw_thread CASCADE");
    }

    @Test
    void manualResumeMustNotReleaseApprovalWait() {
        UUID run = running("bank-a");
        flows.control(run, "bank-a", "analyst", false);
        flows.control(run, "bank-a", "analyst", true);
        assertThat(status(run)).isEqualTo("READY");
        UUID other = running("bank-a");
        UUID id = request(other, "bank-a");
        assertThatThrownBy(() -> flows.control(other, "bank-a", "analyst", true))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThat(status(other)).isEqualTo("PAUSED");
        var foreign = new Caller("bank-b", "reviewer", Set.of("review"), "gateway");
        assertThatThrownBy(() -> approvals.decide(foreign, other, id, true, "跨租户"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        var reviewer = new Caller("bank-a", "reviewer", Set.of("review"), "gateway");
        approvals.decide(reviewer, other, id, true, "核对通过");
        assertThat(status(other)).isEqualTo("READY");
        assertThat(approval(id)).isEqualTo("APPROVED");
        assertThatThrownBy(() -> approvals.decide(reviewer, other, id, false, "重复审批"))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(resumes(other)).isOne();
        assertThat(db.queryForObject("SELECT resume_epoch FROM gw_run WHERE id = ?", Integer.class, other)).isOne();
    }

    @Test
    void terminalFlowSettlesExpiredRequestWithoutResuming() {
        UUID run = running("bank-a");
        UUID id = request(run, "bank-a");
        db.update("UPDATE flow_instance SET status = 'SUCCEEDED' WHERE id = ?", run);
        db.update("UPDATE gw_run SET state = 'DONE' WHERE id = ?", run);
        overdue(id, 1);
        approvals.expire();
        assertThat(approval(id)).isEqualTo("EXPIRED");
        assertThat(status(run)).isEqualTo("SUCCEEDED");
        assertThat(resumes(run)).isZero();
    }

    @Test
    void staleExpiryCannotResumeDifferentApprovalOnSameRun() {
        UUID run = running("bank-a");
        UUID current = request(run, "bank-a");
        UUID stale = UUID.randomUUID();
        db.update("""
            INSERT INTO hitl_request (id, run_id, tenant, subject, thread_id, tool_name, args_hash, arguments)
            SELECT ?, run_id, tenant, subject, thread_id, 'older', args_hash, arguments FROM hitl_request WHERE id = ?
            """, stale, current);
        var reviewer = new Caller("bank-a", "reviewer", Set.of("review"), "gateway");
        assertThatThrownBy(() -> approvals.decide(reviewer, run, stale, true, "错误的等待项"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        overdue(stale, 1);
        approvals.expire();
        assertThat(approval(stale)).isEqualTo("EXPIRED");
        assertThat(approval(current)).isEqualTo("PENDING");
        assertThat(status(run)).isEqualTo("PAUSED");
        overdue(current, 1);
        approvals.expire();
        approvals.expire();
        assertThat(status(run)).isEqualTo("READY");
        assertThat(resumes(run)).isOne();
    }

    @Test
    void lockedFlowDoesNotDelayOtherTenants() {
        UUID busy = running("bank-a");
        UUID other = running("bank-b");
        UUID first = request(busy, "bank-a");
        UUID second = request(other, "bank-b");
        overdue(first, 2);
        overdue(second, 1);
        context.getBean(TransactionTemplate.class).executeWithoutResult(tx -> {
            db.queryForObject("SELECT id FROM flow_instance WHERE id = ? FOR UPDATE", UUID.class, busy);
            // 模拟另一实例仍持有首条流程的行锁，定时任务使用独立连接。
            assertTimeoutPreemptively(Duration.ofSeconds(5), approvals::expire);
            assertThat(approval(first)).isEqualTo("PENDING");
            assertThat(approval(second)).isEqualTo("EXPIRED");
        });
        approvals.expire();
        assertThat(resumes(busy)).isOne();
        assertThat(resumes(other)).isOne();
    }

    @Test
    void firstWriteFailureRollsBackOnlyItsOwnTenantAndCanRetry() {
        UUID first = running("bank-a");
        UUID second = running("bank-b");
        UUID bad = request(first, "bank-a");
        UUID good = request(second, "bank-b");
        overdue(bad, 2);
        overdue(good, 1);
        db.execute("ALTER TABLE gw_event ADD CONSTRAINT fail_first CHECK (run_id <> '" + first + "') NOT VALID");
        try {
            approvals.expire();
            assertThat(approval(bad)).isEqualTo("PENDING");
            assertThat(status(first)).isEqualTo("PAUSED");
            assertThat(approval(good)).isEqualTo("EXPIRED");
            assertThat(status(second)).isEqualTo("READY");
        } finally {
            db.execute("ALTER TABLE gw_event DROP CONSTRAINT fail_first");
        }
        approvals.expire();
        assertThat(approval(bad)).isEqualTo("EXPIRED");
        assertThat(resumes(first)).isOne();
        assertThat(resumes(second)).isOne();
    }

    private UUID running(String tenant) {
        UUID run = UUID.randomUUID();
        db.update("INSERT INTO gw_thread (id, tenant, owner_id, title) VALUES (?, ?, 'analyst', '测试')", run, tenant);
        db.update("""
            INSERT INTO gw_run (id, thread_id, tenant, owner_id, fingerprint, payload, scopes, plan, state, attempt, lease_until)
            VALUES (?, ?, ?, 'analyst', 'test', '{}', '[]', '{}', 'RUNNING', 1, now() + interval '1 minute')
            """, run, run, tenant);
        db.update("""
            INSERT INTO flow_instance (id, tenant, owner_id, question, plan, status, lease_until)
            VALUES (?, ?, 'analyst', '测试', '{}', 'RUNNING', now() + interval '1 minute')
            """, run, tenant);
        return run;
    }

    private UUID request(UUID run, String tenant) {
        var actor = new Caller(tenant, "analyst", Set.of("research"), "gateway");
        return approvals.check(actor, new Attempt(run, 0, 1), run, "tool", "a".repeat(64), Map.of()).id();
    }

    private void overdue(UUID id, int minutes) {
        db.update("UPDATE hitl_request SET expires_at = now() - ? * interval '1 minute' WHERE id = ?", minutes, id);
    }

    private String status(UUID run) {
        return db.queryForObject("SELECT status FROM flow_instance WHERE id = ?", String.class, run);
    }

    private String approval(UUID id) {
        return db.queryForObject("SELECT status FROM hitl_request WHERE id = ?", String.class, id);
    }

    private int resumes(UUID run) {
        return db.queryForObject("SELECT count(*) FROM flow_event WHERE run_id = ? AND kind = 'RESUMED'", Integer.class, run);
    }
}
