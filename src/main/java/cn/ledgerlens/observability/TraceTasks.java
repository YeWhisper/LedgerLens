package cn.ledgerlens.observability;

import io.micrometer.context.ContextSnapshotFactory;
import java.util.concurrent.Callable;

/**
 * 在提交时捕获链路，在执行任务的线程上安装并恢复原上下文。
 *
 * @author LedgerLens
 */
public final class TraceTasks {
    private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder().build();

    private TraceTasks() {
    }

    public static Runnable capture(Runnable task) {
        var snapshot = SNAPSHOTS.captureAll();
        String traceId = FailureLog.currentId();
        return () -> {
            try (var context = snapshot.setThreadLocals(); var trace = FailureLog.bind(traceId)) {
                task.run();
            }
        };
    }

    public static <T> Callable<T> capture(Callable<T> task) {
        var snapshot = SNAPSHOTS.captureAll();
        String traceId = FailureLog.currentId();
        return () -> {
            try (var context = snapshot.setThreadLocals(); var trace = FailureLog.bind(traceId)) {
                return task.call();
            }
        };
    }
}
