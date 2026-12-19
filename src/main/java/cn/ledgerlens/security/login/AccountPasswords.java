package cn.ledgerlens.security.login;

import cn.ledgerlens.shared.Problem;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Component;

/** 统一新密码策略，保留历史 BCrypt 账号的验密能力。摘要计算不占数据库连接。 */
@Component
@Profile("accounts")
class AccountPasswords {
    private static final String PREFIX = "{pbkdf2-v1}";
    private static final int MIN_LENGTH = 15;
    private static final int MAX_LENGTH = 128;
    private static final int BCRYPT_MAX_BYTES = 72;
    private final Semaphore permits = new Semaphore(4);
    private final BCryptPasswordEncoder legacy = new BCryptPasswordEncoder();
    private final Pbkdf2PasswordEncoder encoder = new Pbkdf2PasswordEncoder("", 16, 600_000,
        Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    private final String dummyHash;

    AccountPasswords() {
        encoder.setEncodeHashAsBase64(true);
        dummyHash = encode(java.util.UUID.randomUUID().toString());
    }

    String encode(String password) {
        return compute(() -> PREFIX + encoder.encode(password));
    }

    String newPassword(String username, String password) {
        if (!acceptable(password)) {
            throw Problem.bad("WEAK_PASSWORD");
        }
        String content = password.strip();
        if (content.codePointCount(0, content.length()) < MIN_LENGTH || content.equalsIgnoreCase(username)
            || content.codePoints().distinct().limit(2).count() < 2) {
            throw Problem.bad("WEAK_PASSWORD");
        }
        return encode(password);
    }

    boolean matches(String password, String hash) {
        if (!acceptable(password)) {
            return false;
        }
        String stored = hash == null ? dummyHash : hash;
        if (stored.startsWith(PREFIX)) {
            return compute(() -> encoder.matches(password, stored.substring(PREFIX.length()))) && hash != null;
        }
        return password.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES
            && compute(() -> legacy.matches(password, stored));
    }

    private static boolean acceptable(String password) {
        return password != null && !password.isBlank() && password.length() <= MAX_LENGTH * 2
            && password.codePointCount(0, password.length()) <= MAX_LENGTH
            && password.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE);
    }

    private <T> T compute(Supplier<T> operation) {
        if (!permits.tryAcquire()) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_BUSY");
        }
        try {
            return operation.get();
        } finally {
            permits.release();
        }
    }
}
