package cn.ledgerlens.security.login;

import cn.ledgerlens.shared.Problem;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Semaphore;

/** 初始化三个岗位账号，并用数据库中的密码摘要、岗位和租户认证登录请求。 */
@Service
@Profile("accounts")
@DependsOnDatabaseInitialization
class WorkbenchAccounts {
    private static final int MAX_PASSWORD_BYTES = 72;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AccountMapper mapper;
    private final AccountFiles files;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final String dummyHash = passwords.encode(randomPassword());
    private final Semaphore passwordChecks = new Semaphore(4);

    WorkbenchAccounts(AccountMapper mapper, AccountFiles files) {
        this.mapper = mapper;
        this.files = files;
    }

    /**
     * init 初始化
     * @throws IOException
     */
    @PostConstruct
    void provision() throws IOException {
        for (String role : List.of("analyst", "reviewer", "operator")) {
            if (mapper.existsByUsername(role)) {
                continue;
            }
            // 生成文件并返回文件内容初始口令
            byte[] initial = files.readOrCreate(role + ".password",
                () -> randomPassword().getBytes(StandardCharsets.UTF_8));
            try {
                // 保存
                mapper.initialize(role, passwords.encode(new String(initial, StandardCharsets.UTF_8)), role);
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
        // 限制并发登录
        if (!passwordChecks.tryAcquire()) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_BUSY");
        }
        try {
            // 查询账号信息
            var account = mapper.enabledAccount(username);
            // 验证口令
            // 未知账号也计算一次摘要，所有失败响应使用同一文案。
            boolean matches = passwords.matches(password, account == null ? dummyHash : account.hash());
            if (account == null) {
                throw denied();
            }
            if (!matches) {
                // 更新失败次数和锁定时间
                mapper.failed(username, account.hash());
                throw denied();
            }
            // 验密时不占数据库行锁。签发前再次确认账号、口令和岗位仍然有效。
            int changed = mapper.authenticated(username, account.hash(), account.tenant(), account.role());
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

    record Principal(String username, String tenant, String scopes) {}
}
