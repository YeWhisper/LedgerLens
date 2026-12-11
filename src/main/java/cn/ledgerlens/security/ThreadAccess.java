package cn.ledgerlens.security;

import cn.ledgerlens.shared.Problem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 会话及其中的文件只能由本租户的创建者读取。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class ThreadAccess {
    private final JdbcTemplate db;

    public ThreadAccess(JdbcTemplate db) {
        this.db = db;
    }

    public void requireOwner(Identity who, UUID thread) {
        if (!db.queryForObject("SELECT EXISTS(SELECT 1 FROM gw_thread WHERE id=? AND tenant=? AND owner_id=?)",
            Boolean.class, thread, who.tenant(), who.user())) {
            throw Problem.missing();
        }
    }
}
