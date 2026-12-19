package cn.ledgerlens.security.login;

import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.shared.Problem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 自管账号共用的来源限流、审计和过期数据清理。 */
@Component
@Profile("accounts")
class AccountSecurity {
    private final AccountMapper mapper;

    AccountSecurity(AccountMapper mapper) {
        this.mapper = mapper;
    }

    void limit(String action, String source, int perMinute) {
        // 只用容器解析的来源地址，不直接信任客户端提交的转发头。
        try {
            byte[] key = (action + ":" + source).getBytes(StandardCharsets.UTF_8);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
            if (mapper.acquire(digest, perMinute) != 1) {
                throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "ACCOUNT_RATE_LIMITED");
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    void audit(String tenant, String actor, String action, String username, UUID applicationId, String role) {
        mapper.audit(new AccountMapper.Event(UUID.randomUUID(), FailureLog.currentId(), tenant, actor,
            action, username, applicationId, role));
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    void purgeExpired() {
        try {
            mapper.purgeExpired();
        } catch (RuntimeException e) {
            FailureLog.warn(AccountSecurity.class, e, "Account cleanup failed, retrying next minute");
        }
    }
}
