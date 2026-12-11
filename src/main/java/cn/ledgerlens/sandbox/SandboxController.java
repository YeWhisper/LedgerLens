package cn.ledgerlens.sandbox;

import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 为已授权会话提供沙箱准备、文件传输和持仓限额计算接口。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestController
@RequestMapping("/v2/threads/{thread}/sandbox")
class SandboxController {
    private final SandboxWorkspace sandbox;

    SandboxController(SandboxWorkspace sandbox) {
        this.sandbox = sandbox;
    }

    @PostMapping
    CompletableFuture<JsonNode> prepare(JwtAuthenticationToken auth, @PathVariable UUID thread) {
        return sandbox.execute(Identity.from(auth), thread, "sync", null, null);
    }

    @PutMapping("/files/{name}")
    CompletableFuture<JsonNode> upload(JwtAuthenticationToken auth, @PathVariable UUID thread,
        @PathVariable String name, @RequestBody Upload body) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(Objects.requireNonNullElse(body.base64(), ""));
        } catch (IllegalArgumentException e) {
            throw Problem.bad("INVALID_BASE64", e);
        }
        if (body.base64() == null || bytes.length > 24576) {
            throw Problem.bad("SANDBOX_FILE_SIZE");
        }
        return sandbox.execute(Identity.from(auth), thread, "sync", name, bytes);
    }

    @GetMapping(value = "/files/{name}", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    byte[] download(JwtAuthenticationToken auth, @PathVariable UUID thread, @PathVariable String name) {
        return sandbox.download(Identity.from(auth), thread, name);
    }

    @PostMapping("/limits/{name}")
    CompletableFuture<JsonNode> limits(JwtAuthenticationToken auth, @PathVariable UUID thread,
        @PathVariable String name) {
        return sandbox.execute(Identity.from(auth), thread, "limits", name, null);
    }

    /**
     * 接收浏览器以 Base64 编码提交的文件内容。
     */
    record Upload(String base64) {
    }
}
