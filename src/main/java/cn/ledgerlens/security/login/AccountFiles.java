package cn.ledgerlens.security.login;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Supplier;

/** 保存本机签名私钥和初始口令。多个进程共用目录时，只有第一个会创建文件。 */
@Component
@Profile("accounts")
class AccountFiles {
    private final Path directory;
    private final Object fileLock = new Object();

    AccountFiles(@Value("${ledger.accounts.directory}") Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        Files.createDirectories(this.directory, permissions("rwx------"));
    }

    byte[] readOrCreate(String name, Supplier<byte[]> generate) throws IOException {
        synchronized (fileLock) {
            try (var channel = FileChannel.open(directory.resolve(".init.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.lock()) {
                Path file = directory.resolve(name);
                if (Files.exists(file)) {
                    return Files.readAllBytes(file);
                }
                // 随机生成文件 .init-23133.tmp
                Path draft = Files.createTempFile(directory, ".init-", ".tmp", permissions("rw-------"));
                try {
                    // 随机生成初始口令
                    byte[] value = generate.get();
                    Files.write(draft, value);
                    Files.move(draft, file, StandardCopyOption.ATOMIC_MOVE);
                    return value;
                } finally {
                    // 说明已经有了不用移动删除原来那个
                    Files.deleteIfExists(draft);
                }
            }
        }
    }

    private FileAttribute<?>[] permissions(String mode) {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))};
        }
        // Windows 使用当前用户配置目录继承的 ACL。
        return new FileAttribute<?>[0];
    }
}
