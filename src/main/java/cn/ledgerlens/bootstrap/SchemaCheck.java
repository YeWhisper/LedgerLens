package cn.ledgerlens.bootstrap;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 在服务启动时检查关键表和列是否可读取，尽早发现遗漏的数据库迁移。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Configuration
class SchemaCheck {
    @Bean
    ApplicationRunner checkSchema(JdbcTemplate db) {
        return args -> db.execute("""
            SELECT r.workflow,s.payload,e.kind,g.mounted_plan,st.version,h.status,m.child_id,ws.updated_at,a.attempt
            FROM research_run r,snapshot s,run_event e,gw_run g,agent_state st,hitl_request h,gw_mount m,sandbox_session ws,document_archive a LIMIT 0
            """);
    }
}
