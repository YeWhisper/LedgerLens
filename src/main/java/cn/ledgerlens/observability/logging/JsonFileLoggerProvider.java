package cn.ledgerlens.observability.logging;

import cn.ledgerlens.observability.BizEvent;
import cn.ledgerlens.observability.BizLoggerProvider;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 默认 JSONL Provider。追加写入与业务线程同步，错误显式返回日志，不在静默队列中丢失审计事件。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class JsonFileLoggerProvider implements BizLoggerProvider {
    private final ObjectMapper json;
    private final Path file;
    private final Object writeLock = new Object();

    public JsonFileLoggerProvider(ObjectMapper json,
        @Value("${ledger.observability.json-log:logs/ledgerlens-biz.jsonl}") String file) {
        this.json = json;
        this.file = file.isBlank() ? null : Path.of(file).toAbsolutePath().normalize();
    }

    @Override
    public void accept(BizEvent event) {
        if (file == null) {
            return;
        }
        try {
            byte[] line = (json.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                Files.createDirectories(file.getParent());
                Files.write(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot append business JSON log", ex);
        }
    }
}
