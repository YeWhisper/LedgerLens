package cn.ledgerlens.sandbox;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.security.ThreadAccess;
import cn.ledgerlens.shared.Problem;
import org.springframework.http.HttpStatus;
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
    private final SandboxMapper mapper;
    private final ThreadAccess threads;

    SandboxFiles(SandboxMapper mapper, ThreadAccess threads) {
        this.mapper = mapper;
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
        mapper.lockTenant(who.tenant());
        mapper.ensureSession(thread, who.tenant());
        mapper.touch(thread);
        if (mapper.sessionCount(who.tenant()) > 16) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "SANDBOX_SESSION_LIMIT");
        }
        if (file != null) {
            name(file);
            if (content == null || content.length > 24576) {
                throw Problem.bad("SANDBOX_FILE_SIZE");
            }
            mapper.putFile(thread, file, content);
        }
        var files = new LinkedHashMap<String, String>();
        mapper.files(thread).forEach(row -> files.put(row.name(), Base64.getEncoder().encodeToString(row.content())));
        if (files.size() > 8) {
            throw Problem.bad("SANDBOX_FILE_LIMIT");
        }
        return files;
    }

    @Scheduled(fixedDelay = 600000)
    void expire() {
        mapper.expire();
    }
}
