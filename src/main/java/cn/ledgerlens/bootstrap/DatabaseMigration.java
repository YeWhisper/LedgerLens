package cn.ledgerlens.bootstrap;

import org.flywaydb.core.Flyway;

import java.sql.DriverManager;
import java.util.regex.Pattern;

/**
 * 单独的部署入口使用表所有者凭据。在线服务只持有运行角色，审计与快照仅可追加。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class DatabaseMigration {
    private DatabaseMigration() {
    }

    public static void run() throws Exception {
        String url = required("DB_URL");
        String owner = required("DB_USER");
        String password = required("DB_PASSWORD");
        String role = required("DB_RUNTIME_ROLE");
        if (!Pattern.matches("[a-z][a-z0-9_]{0,62}", role) || owner.equals(role)) {
            throw new IllegalArgumentException("DB_RUNTIME_ROLE must be a separate lower-case PostgreSQL role");
        }
        Flyway.configure().dataSource(url, owner, password).defaultSchema("public").load().migrate();
        // GRANT 的角色名不能用 JDBC 值占位；先限制成 PostgreSQL 标识符，再作标识符引用。
        String grantee = "\"" + role + "\"";
        try (var connection = DriverManager.getConnection(url, owner, password);
            var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                sql.execute("GRANT USAGE ON SCHEMA public TO " + grantee);
                sql.execute("GRANT INSERT ON public.workbench_provisioning TO " + grantee);
                sql.execute("GRANT SELECT, INSERT, UPDATE(failures,locked_until,password_hash) ON public.workbench_account TO " + grantee);
                sql.execute("GRANT SELECT, INSERT, DELETE ON public.workbench_application, public.workbench_session TO " + grantee);
                sql.execute("GRANT UPDATE(application_id,full_name,password_hash,submitted_at) ON public.workbench_application TO " + grantee);
                sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON public.workbench_request_limit TO " + grantee);
                sql.execute("GRANT INSERT ON public.workbench_account_event TO " + grantee);
                sql.execute("GRANT SELECT,INSERT ON public.snapshot,public.run_event,public.research_run TO " + grantee);
                sql.execute(
                    "GRANT UPDATE(status,attempts,available_at,lease_until,result) ON public.research_run TO " + grantee);
                sql.execute("GRANT USAGE ON SEQUENCE public.run_event_seq_seq TO " + grantee);
                sql.execute(
                    "GRANT SELECT,INSERT,UPDATE ON gw_run, flow_instance,flow_step,flow_checkpoint,flow_todo,ops_asset," + "intel_turn,intel_summary,intel_profile,intel_memory,hitl_request,document_archive TO " + grantee);
                sql.execute(
                    "GRANT SELECT,INSERT ON gw_thread,gw_event,gw_document,gw_mount,flow_event,ops_version,ops_release TO " + grantee);
                sql.execute("GRANT USAGE ON SEQUENCE gw_event_seq_seq,flow_event_seq_seq,intel_turn_seq_seq TO " + grantee);
                sql.execute(
                    "GRANT SELECT,INSERT,UPDATE,DELETE ON public.agent_state,public.sandbox_session,public.sandbox_file TO " + grantee);
                connection.commit();
            } catch (java.sql.SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (java.sql.SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + name);
        }
        return value;
    }
}
