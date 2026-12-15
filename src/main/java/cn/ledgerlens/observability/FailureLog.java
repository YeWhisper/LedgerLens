package cn.ledgerlens.observability;

import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;

/**
 * 记录可追溯的故障。第三方异常消息可能包含令牌、SQL 参数或金融原文，仅复制类型与栈帧。
 *
 * @author LedgerLens
 */
public final class FailureLog {
    private static final String TRACE_ID = "traceId";

    private FailureLog() {
    }

    public static String currentId() {
        String traceId = MDC.get(TRACE_ID);
        return traceId == null ? UUID.randomUUID().toString().replace("-", "") : traceId;
    }

    /** 在线程复用或嵌套执行结束时恢复进入前的链路。 */
    public static Scope bind(String traceId) {
        // 获取当前traceId   以前的id previous
        String previous = MDC.get(TRACE_ID);
        MDC.put(TRACE_ID, traceId == null ? currentId() : traceId);
        return () -> {
            if (previous == null) {
                MDC.remove(TRACE_ID);
            } else {
                // 可以恢复以前的id 就是把当前的id当为key 上一个id为value 塞进当前的上下文
                MDC.put(TRACE_ID, previous);
            }
        };
    }

    public static void warn(Class<?> owner, Throwable failure, String message, Object... arguments) {
        var logger = LoggerFactory.getLogger(owner);
        if (!logger.isWarnEnabled()) {
            return;
        }
        var log = logger.atWarn().addArgument(currentId());
        for (Object argument : arguments) {
            log.addArgument(argument);
        }
        log.setCause(redact(failure, Collections.newSetFromMap(new IdentityHashMap<>())))
            .log("traceId={} " + message);
    }

    private static Throwable redact(Throwable source, Set<Throwable> seen) {
        Throwable safe = new Throwable(source.getClass().getName());
        safe.setStackTrace(source.getStackTrace());
        if (seen.add(source)) {
            if (source.getCause() != null) {
                safe.initCause(redact(source.getCause(), seen));
            }
            for (Throwable suppressed : source.getSuppressed()) {
                safe.addSuppressed(redact(suppressed, seen));
            }
        }
        return safe;
    }

    /** 用于 try-with-resources 的 MDC 作用域。 */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
