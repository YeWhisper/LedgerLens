package cn.ledgerlens.security.login;

import cn.ledgerlens.bootstrap.LedgerPersistence;
import cn.ledgerlens.testing.HttpFixture;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 使用独立 PostgreSQL 模式验证旧库升级、并发开户和到期申请的替换。 */
class AccountLifecycleIT {
    private static final String TENANT = "local-desk";
    private final String schema = "account_it_" + UUID.randomUUID().toString().replace("-", "");
    @TempDir
    private Path directory;
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private AccountMapper accounts;
    private RegistrationMapper applications;

    @BeforeEach
    void prepare() throws Exception {
        String url = HttpFixture.env("URL");
        source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            HttpFixture.env("USER"), HttpFixture.env("PASSWORD"));
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var session = new SqlSessionTemplate(LedgerPersistence.ledgerSqlSessionFactory(source));
        accounts = session.getMapper(AccountMapper.class);
        applications = session.getMapper(RegistrationMapper.class);
    }

    @AfterEach
    void cleanup() {
        db.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    private void migrate() {
        Flyway.configure().dataSource(source).schemas(schema).load().migrate();
    }

    private WorkbenchAccounts instance() throws Exception {
        return new WorkbenchAccounts(accounts, new AccountFiles(directory), new AccountPasswords(),
            new AccountSecurity(accounts), tx);
    }

    @Test
    void concurrentFirstStartAndRestartPreserveRevocations() throws Exception {
        migrate();
        var first = instance();
        var second = instance();
        race(first::provision, second::provision);
        assertThat(db.queryForList("SELECT username FROM workbench_account", String.class))
            .containsExactlyInAnyOrder("analyst", "reviewer", "operator");
        assertThat(db.queryForObject("SELECT count(*) FROM workbench_provisioning", Integer.class)).isOne();
        db.update("DELETE FROM workbench_account WHERE username = 'operator'");
        db.update("UPDATE workbench_account SET enabled = false WHERE username = 'reviewer'");
        instance().provision();
        assertThat(db.queryForList("SELECT username FROM workbench_account WHERE enabled", String.class))
            .containsExactly("analyst");
        assertThat(db.queryForObject("SELECT enabled FROM workbench_account WHERE username = 'reviewer'", Boolean.class))
            .isFalse();
        db.update("DELETE FROM workbench_account");
        instance().provision();
        assertThat(accounts.hasAccounts()).isFalse();
    }

    @Test
    void failedSecondPasswordRollsBackMarkerAndFirstAccount() throws Exception {
        migrate();
        var service = instance();
        Path blocker = Files.createDirectory(directory.resolve("reviewer.password"));
        assertThatThrownBy(service::provision).isInstanceOf(UncheckedIOException.class);
        assertThat(accounts.hasAccounts()).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM workbench_provisioning", Integer.class)).isZero();
        Files.delete(blocker);
        service.provision();
        assertThat(db.queryForObject("SELECT count(*) FROM workbench_account", Integer.class)).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void upgradeRemembersAnInstallationWhenOnlyDisabledAccountOrAuditRemains(boolean disabled) throws Exception {
        Flyway.configure().dataSource(source).schemas(schema).target("16").load().migrate();
        if (disabled) {
            accounts.initialize("reviewer", "old", "reviewer");
            db.update("UPDATE workbench_account SET enabled = false");
        } else {
            new AccountSecurity(accounts).audit(TENANT, "operator", "LOGIN", "operator", null, "operator");
        }
        migrate();
        assertThat(db.queryForObject("SELECT count(*) FROM workbench_provisioning", Integer.class)).isOne();
        db.update("DELETE FROM workbench_account");
        instance().provision();
        assertThat(accounts.hasAccounts()).isFalse();
        assertThat(directory.resolve("operator.password")).doesNotExist();
    }

    @Test
    void replacementAtSevenDaysChangesIdentityAndKeepsTheNewApplication() {
        migrate();
        UUID old = UUID.randomUUID();
        UUID fresh = UUID.randomUUID();
        // PostgreSQL 的 now() 在同一事务中固定，可精确覆盖七天边界。
        tx.executeWithoutResult(status -> {
            applications.submit(old, TENANT, "alice", "张三", "old");
            db.update("UPDATE workbench_application SET submitted_at = now() - INTERVAL '7 days' + INTERVAL '1 microsecond'");
            assertThat(applications.submit(UUID.randomUUID(), TENANT, "alice", "赵六", "early")).isZero();
            db.update("UPDATE workbench_application SET submitted_at = now() - INTERVAL '7 days'");
            assertThat(applications.submit(UUID.randomUUID(), "other", "alice", "李四", "foreign")).isZero();
            assertThat(applications.submit(fresh, TENANT, "alice", "王五", "new")).isOne();
            assertThat(applications.submit(UUID.randomUUID(), TENANT, "alice", "赵六", "duplicate")).isZero();
            accounts.purgeExpired();
            assertThat(applications.pending(TENANT, "alice")).singleElement().satisfies(row -> {
                assertThat(row.id()).isEqualTo(fresh);
                assertThat(row.fullName()).isEqualTo("王五");
            });
            assertThat(applications.approve(TENANT, old, "analyst")).isNull();
            assertThat(applications.approve(TENANT, fresh, "analyst")).isEqualTo("alice");
            assertThat(accounts.enabledAccount("alice", "alice").hash()).isEqualTo("new");
        });
    }

    @Test
    void racingResubmissionsCreateOneValidReceiptAndOneAudit() throws Exception {
        migrate();
        applications.submit(UUID.randomUUID(), TENANT, "alice", "张三", "old");
        db.update("UPDATE workbench_application SET submitted_at = now() - INTERVAL '8 days'");
        var service = new Registrations(applications, new AccountSecurity(accounts), new AccountPasswords(), tx);
        UUID[] receipts = new UUID[2];
        race(() -> receipts[0] = service.apply("ALICE", "李四", UUID.randomUUID().toString(), "one"),
            () -> receipts[1] = service.apply("alice", "王五", UUID.randomUUID().toString(), "two"));
        var pending = applications.pending(TENANT, "alice");
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).id()).isIn(receipts[0], receipts[1]);
        assertThat(db.queryForList("SELECT application_id FROM workbench_account_event WHERE action = 'APPLIED'", UUID.class))
            .containsExactly(pending.get(0).id());
    }

    private static void race(Runnable first, Runnable second) throws Exception {
        var start = new CyclicBarrier(2);
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
            new ThreadPoolExecutor.AbortPolicy());
        try {
            var other = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                second.run();
                return null;
            });
            start.await(10, TimeUnit.SECONDS);
            first.run();
            other.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
