package cn.ledgerlens.security.login;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 管理工作台预置账号、密码和可撤销会话。 */
@Service
@Profile("accounts")
@DependsOnDatabaseInitialization
class WorkbenchAccounts {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int SESSION_SECONDS = 3600;
    private static final int LOGIN_PER_MINUTE = 30;
    private final AccountMapper mapper;
    private final AccountFiles files;
    private final AccountPasswords passwords;
    private final AccountSecurity security;
    private final TransactionTemplate tx;

    WorkbenchAccounts(AccountMapper mapper, AccountFiles files, AccountPasswords passwords,
        AccountSecurity security, TransactionTemplate tx) {
        this.mapper = mapper;
        this.files = files;
        this.passwords = passwords;
        this.security = security;
        this.tx = tx;
    }

    @PostConstruct
    void provision() {
        // 唯一标记与账号一起提交。其他实例等待该事务结束，失败回滚后可以重新争用。
        tx.executeWithoutResult(status -> {
            if (mapper.claimProvisioning() == 0 || mapper.hasAccounts()) {
                return;
            }
            try {
                createInitialAccounts();
            } catch (IOException e) {
                throw new UncheckedIOException("工作台初始口令读写失败", e);
            }
        });
    }

    private void createInitialAccounts() throws IOException {
        for (String role : List.of("analyst", "reviewer", "operator")) {
            byte[] initial = files.readOrCreate(role + ".password",
                () -> randomPassword().getBytes(StandardCharsets.UTF_8));
            try {
                mapper.initialize(role, passwords.encode(new String(initial, StandardCharsets.UTF_8)), role);
            } finally {
                Arrays.fill(initial, (byte) 0);
            }
        }
    }

    Session authenticate(String username, String password, String source) {
        security.limit("login", source, LOGIN_PER_MINUTE);
        var account = verify(username == null ? "" : username.strip(), password, HttpStatus.UNAUTHORIZED);
        String scopes = switch (account.role()) {
            case "analyst" -> "research ingest";
            case "reviewer" -> "research review";
            case "operator" -> "research ops";
            default -> throw new Problem(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
        };
        Instant now = Instant.now();
        var session = new Session(UUID.randomUUID().toString(), account.name(), account.tenant(), scopes,
            now, now.plusSeconds(SESSION_SECONDS));
        // 验密不持锁。会话登记与账号复核在同一事务，避免改密撤销之后再签发旧密码的会话。
        tx.executeWithoutResult(status -> {
            if (mapper.authenticated(account.name(), account.hash(), account.tenant(), account.role()) != 1) {
                throw new Problem(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
            }
            mapper.openSession(session.id(), account, session.expiresAt());
            security.audit(account.tenant(), account.name(), "LOGIN", account.name(), null, account.role());
        });
        return session;
    }

    private AccountMapper.Account verify(String username, String password, HttpStatus failure) {
        if (username.isBlank() || username.length() > 120 || username.indexOf(0) >= 0) {
            throw new Problem(failure, "INVALID_CREDENTIALS");
        }
        var account = mapper.enabledAccount(username, username.toLowerCase(Locale.ROOT));
        boolean matches = passwords.matches(password, account == null ? null : account.hash());
        if (!matches || account == null) {
            // 失败计数单独提交，不能被后续的认证异常回滚。
            if (account != null) {
                tx.executeWithoutResult(status -> {
                    if (mapper.failed(account.name(), account.hash()) == 1) {
                        security.audit(account.tenant(), account.name(), "PASSWORD_FAILED", account.name(), null, null);
                    }
                });
            }
            throw new Problem(failure, "INVALID_CREDENTIALS");
        }
        return account;
    }

    void changePassword(Identity user, String current, String replacement, String source) {
        security.limit("login", source, LOGIN_PER_MINUTE);
        var account = verify(user.user(), current, HttpStatus.BAD_REQUEST);
        if (!account.tenant().equals(user.tenant()) || !account.name().equals(user.user())) {
            throw Problem.conflict("ACCOUNT_CHANGED");
        }
        if (current.equals(replacement)) {
            throw Problem.bad("PASSWORD_UNCHANGED");
        }
        String hash = passwords.newPassword(user.user(), replacement);
        tx.executeWithoutResult(status -> {
            if (mapper.changePassword(account, hash) != 1) {
                throw Problem.conflict("ACCOUNT_CHANGED");
            }
            mapper.revoke(user.user(), null);
            security.audit(user.tenant(), user.user(), "PASSWORD_CHANGED", user.user(), null, account.role());
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public void logout(Identity user, String id) {
        if (mapper.revoke(user.user(), id) > 0) {
            security.audit(user.tenant(), user.user(), "LOGOUT", user.user(), null, null);
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 会话标识和签发时间与数据库登记内容保持一致。 */
    record Session(String id, String username, String tenant, String scopes, Instant issuedAt, Instant expiresAt) {}
}
