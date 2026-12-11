package cn.ledgerlens.sandbox;

import cn.ledgerlens.observability.TraceTasks;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import cn.ledgerlens.security.Identity;
import cn.ledgerlens.shared.Problem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * 宿主只运行管理员选定的 OCI 客户端。金融命令、文件和资源限制在隔离实例中生效。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class SandboxWorkspace {
    private static final String KEEPER = """
        import pathlib,time
        alive=pathlib.Path('/work/.alive')
        alive.touch()
        start=time.monotonic()
        while time.monotonic()-start<7200 and time.time()-alive.stat().st_mtime<900:
            time.sleep(5)
        """;
    private final String runtime, image, namespace, program;
    private final SandboxFiles files;
    private final ObjectMapper json;
    private final ThreadPoolExecutor workers =
        new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            new CustomizableThreadFactory("ledger-sandbox-"), new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService pipes = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(4), new CustomizableThreadFactory("ledger-sandbox-pipe-"), new ThreadPoolExecutor.AbortPolicy());

    SandboxWorkspace(SandboxFiles files, ObjectMapper json, @Value("${ledger.sandbox.runtime:disabled}") String runtime,
        @Value("${ledger.sandbox.image:}") String image,
        @Value("${ledger.sandbox.namespace:ledgerlens}") String namespace) throws IOException {
        this.files = files;
        this.json = json;
        this.runtime = runtime;
        this.image = image;
        this.namespace = namespace;
        if (!Set.of("docker", "podman", "disabled").contains(runtime) || !namespace.matches("[a-z0-9-]{1,40}")) {
            throw new IllegalArgumentException("Invalid sandbox settings");
        }
        if (!runtime.equals("disabled") && !image.matches("([a-z0-9./:_-]+@)?sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("A locally installed, digest-pinned Python image is required");
        }
        try (var in = new ClassPathResource("sandbox/workspace.py").getInputStream()) {
            program = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static String instanceName(String ns, String image, Identity who, UUID thread) {
        try {
            var key = String.join("\0", ns, image, who.tenant(), who.user(), thread.toString())
                .getBytes(StandardCharsets.UTF_8);
            return "ledger-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key), 0, 20);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Problem unavailable() {
        return new Problem(HttpStatus.SERVICE_UNAVAILABLE, "SANDBOX_UNAVAILABLE");
    }

    public boolean enabled() {
        return !runtime.equals("disabled");
    }

    void access(Identity who) {
        if (!who.scopes().contains("sandbox")) {
            throw new Problem(HttpStatus.FORBIDDEN, "SANDBOX_SCOPE_REQUIRED");
        }
        if (!enabled()) {
            throw unavailable();
        }
    }

    CompletableFuture<JsonNode> execute(Identity who, UUID thread, String operation, String file, byte[] upload) {
        access(who);
        if (!Set.of("sync", "limits").contains(operation)) {
            throw Problem.bad("SANDBOX_OPERATION");
        }
        if (file != null) {
            SandboxFiles.name(file);
        }
        if (operation.equals("limits") && file == null) {
            throw Problem.bad("SANDBOX_FILE_NAME");
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                var inputs = files.sync(who, thread, upload != null ? file : null, upload);
                if (operation.equals("limits") && !inputs.containsKey(file)) {
                    throw Problem.missing();
                }
                String name = instanceName(namespace, image, who, thread);
                ensure(name);
                var payload = new LinkedHashMap<String, Object>();
                payload.put("operation", operation);
                payload.put("files", inputs);
                payload.put("file", file);
                try {
                    var result = cli(List.of("exec", "-i", name, "python3", "-I", "-c", program),
                        json.writeValueAsBytes(payload), 9);
                    if (result.code() == 2) {
                        throw Problem.bad("INVALID_SANDBOX_INPUT");
                    }
                    if (result.code() != 0) {
                        throw unavailable();
                    }
                    return json.readTree(result.data());
                } catch (IOException e) {
                    throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "SANDBOX_UNAVAILABLE", e);
                }
            }, task -> workers.execute(TraceTasks.capture(task)));
        } catch (RejectedExecutionException e) {
            throw new Problem(HttpStatus.TOO_MANY_REQUESTS, "SANDBOX_BUSY", e);
        }
    }

    byte[] download(Identity who, UUID thread, String filename) {
        access(who);
        SandboxFiles.name(filename);
        var snapshot = files.sync(who, thread, null, null);
        if (!snapshot.containsKey(filename)) {
            throw Problem.missing();
        }
        return Base64.getDecoder().decode(snapshot.get(filename));
    }

    private boolean running(String name) {
        var check =
            cli(List.of("inspect", "--format", "{{index .Config.Labels \"ledgerlens.session\"}} {{.State.Running}}",
                name), new byte[0], 4);
        return check.code() == 0 && (name + " true").equals(new String(check.data(), StandardCharsets.UTF_8).trim());
    }

    private void ensure(String name) {
        if (running(name)) {
            return;
        }
        var command = new ArrayList<>(
            List.of("run", "--detach", "--rm", "--pull=never", "--name", name, "--label", "ledgerlens.session=" + name,
                "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                "--user=65532:65532", "--memory=128m", "--cpus=0.5", "--pids-limit=24", "--tmpfs",
                "/work:rw,noexec,nosuid,nodev,size=8m,uid=65532,gid=65532,mode=0700", "--workdir=/work",
                "--entrypoint=python3", image, "-I", "-c", KEEPER));
        // 两个副本可能同时创建，会话名由运行时原子占用。只复用带有本服务标签的存活实例。
        var start = cli(command, new byte[0], 12);
        if (start.code() != 0 && !running(name)) {
            throw unavailable();
        }
    }

    private Result cli(List<String> args, byte[] input, int seconds) {
        var cmd = new ArrayList<String>();
        cmd.add(runtime);
        cmd.addAll(args);
        Process process = null;
        Future<byte[]> pipe = null;
        try {
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            Process child = process;
            pipe = pipes.submit(TraceTasks.capture(() -> {
                try (var output = child.getOutputStream()) {
                    // 把input写到child中 也就是说把内容输出到执行程序中
                    output.write(input);
                }
                try (var stream = child.getInputStream()) {
                    byte[] data = stream.readNBytes(32769);
                    if (data.length > 32768) {
                        throw new IOException("output limit");
                    }
                    return data;
                }
            }));
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                throw unavailable();
            }
            return new Result(process.exitValue(), pipe.get(2, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "SANDBOX_UNAVAILABLE", e);
        } catch (IOException | ExecutionException | TimeoutException e) {
            throw new Problem(HttpStatus.SERVICE_UNAVAILABLE, "SANDBOX_UNAVAILABLE", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (pipe != null && !pipe.isDone()) {
                pipe.cancel(true);
            }
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
        pipes.shutdownNow();
    }

    /**
     * 保存容器命令退出码和返回字节，供调用方判断执行结果。
     */
    private record Result(int code, byte[] data) {
    }

    /**
     * 将沙箱工具固定到当前用户和会话，模型只能操作该工作区中的文件。
     */
    public final class Bound {
        private final Identity who;
        private final UUID thread;

        public Bound(Identity who, UUID thread) {
            this.who = who;
            this.thread = thread;
        }

        @Tool(name = "sandbox_limits",
            description = "在会话沙箱复核已上传的估值 JSON 文件，返回带来源文件名的真实集中度", returnDirect = true)
        public String limits(
            @ToolParam(name = "file", description = "会话中的估值文件名，例如 positions.json") String file) {
            return execute(who, thread, "limits", file, null).join().toString();
        }
    }
}
