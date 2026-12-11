package cn.ledgerlens.security.login;

import cn.ledgerlens.shared.Problem;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/** 初始化三个岗位账号，并用数据库中的密码摘要、岗位和租户认证登录请求。 */
@Service
@Profile("accounts")
@DependsOnDatabaseInitialization
class WorkbenchAccounts {
    private static final int MAX_PASSWORD_BYTES = 72;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate db;
    private final AccountFiles files;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummyHash = passwords.encode(randomPassword());
    private final Semaphore passwordChecks = new Semaphore(4);

    WorkbenchAccounts(JdbcTemplate db, AccountFiles files) {
        this.db = db;
        this.files = files;
    }

    @PostConstruct
    void provision() throws IOException {
        for (String role : List.of("analyst", "reviewer", "operator")) {
            if (Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM workbench_account WHERE username=?)", Boolean.class, role))) {
                continue;
            }
            byte[] initial = files.readOrCreate(role + ".password",
                () -> randomPassword().getBytes(StandardCharsets.UTF_8));
            try {
                db.update("""
                    INSERT INTO workbench_account(username,tenant_id,password_hash,role_name)
                    VALUES (?,'local-desk',?,?) ON CONFLICT (username) DO NOTHING
                    """, role, passwords.encode(new String(initial, StandardCharsets.UTF_8)), role);
            } finally {
                Arrays.fill(initial, (byte) 0);
            }
        }
    }

    Principal authenticate(String username, String password) {
        if (username == null || username.isBlank() || username.length() > 120 || password == null
            || password.isEmpty() || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw denied();
        }
        if (!passwordChecks.tryAcquire()) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_BUSY");
        }
        try {
            var rows = db.query("""
                SELECT username,tenant_id,role_name,password_hash FROM workbench_account
                WHERE username=? AND enabled AND (locked_until IS NULL OR locked_until<=now())
                """, (rs, row) -> new Account(rs.getString("username"), rs.getString("tenant_id"),
                    rs.getString("role_name"), rs.getString("password_hash")), username);
            Account account = rows.isEmpty() ? null : rows.get(0);
            // 未知账号也计算一次摘要，所有失败响应使用同一文案。
            boolean matches = passwords.matches(password, account == null ? dummyHash : account.hash());
            if (account == null) {
                throw denied();
            }
            if (!matches) {
                db.update("""
                    UPDATE workbench_account SET failures=(failures+1)%5,
                      locked_until=CASE WHEN failures=4 THEN now()+interval '5 minutes' END
                    WHERE username=? AND password_hash=? AND enabled AND (locked_until IS NULL OR locked_until<=now())
                    """, username, account.hash());
                throw denied();
            }
            // 验密时不占数据库行锁。签发前再次确认账号、口令和岗位仍然有效。
            int changed = db.update("""
                UPDATE workbench_account SET failures=0,locked_until=NULL WHERE username=? AND password_hash=?
                AND tenant_id=? AND role_name=? AND enabled AND (locked_until IS NULL OR locked_until<=now())
                """, username, account.hash(), account.tenant(), account.role());
            if (changed != 1) {
                throw denied();
            }
            String scopes = switch (account.role()) {
                case "analyst" -> "research ingest";
                case "reviewer" -> "research review";
                case "operator" -> "research ops";
                default -> throw denied();
            };
            return new Principal(account.name(), account.tenant(), scopes);
        } finally {
            passwordChecks.release();
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Problem denied() {
        return new Problem(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
    }

    private record Account(String name, String tenant, String role, String hash) {}
    record Principal(String username, String tenant, String scopes) {}
}
