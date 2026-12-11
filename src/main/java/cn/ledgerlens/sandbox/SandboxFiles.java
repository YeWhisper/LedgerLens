package cn.ledgerlens.sandbox;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.ThreadAccess;
import cn.ledgerlens.shared.Problem;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 在数据库中暂存会话文件，并在读写时校验归属和容量限制。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Service
public class SandboxFiles {
    private final JdbcTemplate db;
    private final ThreadAccess threads;

    SandboxFiles(JdbcTemplate db, ThreadAccess threads) {
        this.db = db;
        this.threads = threads;
    }

    static void name(String n) {
        if (n == null || !n.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,46}\\.(json|txt|csv)")) {
            throw Problem.bad("SANDBOX_FILE_NAME");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, String> sync(Identity who, UUID thread, String file, byte[] content) {
        threads.requireOwner(who, thread);
        db.query("select pg_advisory_xact_lock(hashtextextended(?,47))", rs -> {
        }, who.tenant());
        db.update("insert into sandbox_session(thread_id,tenant) values(?,?) on conflict do nothing", thread,
            who.tenant());
        db.update("update sandbox_session set updated_at=now() where thread_id=?", thread);
        if (db.queryForObject(
            "select count(*) from sandbox_session where tenant=? and updated_at>now()-interval '15 minutes'",
            Integer.class, who.tenant()) > 16) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "SANDBOX_SESSION_LIMIT");
        }
        if (file != null) {
            name(file);
            if (content == null || content.length > 24576) {
                throw Problem.bad("SANDBOX_FILE_SIZE");
            }
            db.update(
                "insert into sandbox_file(thread_id,name,content) values(?,?,?) on conflict(thread_id,name) do update set content=excluded.content",
                thread, file, content);
        }
        var files = new LinkedHashMap<String, String>();
        db.query("select name,content from sandbox_file where thread_id=? order by name", rs -> {
            files.put(rs.getString(1), Base64.getEncoder().encodeToString(rs.getBytes(2)));
        }, thread);
        if (files.size() > 8) {
            throw Problem.bad("SANDBOX_FILE_LIMIT");
        }
        return files;
    }

    @Scheduled(fixedDelay = 600000)
    void expire() {
        db.update("delete from sandbox_session where updated_at<now()-interval '1 day'");
    }
}
