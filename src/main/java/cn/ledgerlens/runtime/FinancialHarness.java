package cn.ledgerlens.runtime;

import cn.ledgerlens.observability.FailureLog;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.transcript.ObjectStoreTranscriptStore;
import io.agentscope.harness.agent.transcript.TranscriptRef;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;

/**
 * 每次执行独享 Harness 工作区。报告仅持久化已确认的工具和转录条数，原始对话留在本次调用内。
 *
 *  金融harness
 * @author LedgerLens
 * @since 2.0.0
 */
public final class FinancialHarness implements AutoCloseable {
    private final HarnessAgent.Builder builder;
    private final ObjectStoreTranscriptStore transcripts;
    private final String tenant;
    private final String name;
    private final Set<String> authorizedTools;
    private Path workspace;

    public FinancialHarness(String tenant, String name, Toolkit tools) {
        this.tenant = tenant;
        this.name = name;
        this.authorizedTools = Set.copyOf(tools.getToolNames());
        var files = new RemoteFilesystem(new InMemoryStore(), List.of("ledgerlens", tenant));
        this.transcripts = new ObjectStoreTranscriptStore(files);
        this.builder = HarnessAgent.builder()
            .name(name)
            .toolkit(tools)
            .abstractFilesystem(files)      // 文件存储
            .transcriptStore(transcripts)   // 转录存储
            .transcriptTenant(tenant)       // 记录租户
            .disableSessionPersistence()    // 禁用会话持久化
            .enableAgentTracingLog(false)   // 避免 SDK 追踪日志记录原始消息
            .disableFilesystemTools()       // 禁用文件系统工具
            .disableShellTool()             // 禁用shell工具
            .disableWebTools()              // 禁用web工具
            .disableSubagents()             // 禁用子agent工具
            .disableMemoryTools()           // 禁用内存工具
            .disableMemoryHooks()           // 禁用内存钩子
            .disableWorkspaceContext()
            .disableAtPathExpansion()       // 禁用路径扩展
            .disableDefaultWorkspaceSkills().disableDynamicSkills().disableToolsConfig();
    }

    public HarnessAgent.Builder builder() { return builder; }

    public HarnessAgent build() {
        // SDK 同时写会话文件镜像。每次运行使用独占目录，关闭后随本次调用一起清理。
        try {
            workspace = Files.createTempDirectory("ledgerlens-harness-");
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        builder.workspace(workspace);
        var agent = builder.build();
        // SDK 还会安装通用等待工具。金融任务只发布本次身份已获授权的业务工具。
        var toolkit = agent.getToolkit();
        for (String tool : Set.copyOf(toolkit.getToolNames())) {
            if (!authorizedTools.contains(tool)) {
                toolkit.removeTool(tool);
            }
        }
        return agent;
    }

    /**
     * 记录的转录条目数
     * @param sessionId
     * @return
     */
    public long recordedEntries(String sessionId) {
        return transcripts.listSegments(new TranscriptRef(tenant, name, sessionId)).stream()
            .mapToLong(segment -> segment.seqEnd() - segment.seqStart() + 1).sum();
    }

    @Override public void close() {
        if (workspace == null) {
            return;
        }
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException failure) {
            FailureLog.warn(FinancialHarness.class, failure, "Harness temporary workspace cleanup failed");
        }
    }
}
