package com.ruoyi.bid.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

@Component
public class BidFiles {
    private static final int LIMIT = 32 * 1024 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(BidFiles.class);
    private final Path root;

    public BidFiles(@Value("${bid.private-dir:${user.home}/.zhibiao/private}") String directory,
                    @Value("${ruoyi.profile}") String publicDirectory) throws IOException {
        root = Files.createDirectories(Path.of(directory)).toRealPath();
        Path uploads = Files.createDirectories(Path.of(publicDirectory)).toRealPath();
        if (root.startsWith(uploads) || uploads.startsWith(root))
            throw new IllegalStateException("标书目录必须与公开上传目录分离。");
    }

    public String put(byte[] bytes) {
        if (bytes.length > LIMIT) throw new BidException(413, "FILE_TOO_LARGE", "文件超出存储上限。");
        String key = UUID.randomUUID().toString();
        try {
            Files.write(path(key), bytes, StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) delete(key);
                }
            });
        }
        return key;
    }

    public byte[] get(String key) {
        Path file = path(key);
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(LIMIT + 1);
            if (data.length > LIMIT) throw new IOException("超过存储上限");
            return data;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void delete(String key) {
        try {
            Files.deleteIfExists(path(key));
        } catch (IOException e) {
            LOG.warn("私有文件清理失败，对象摘要 {}", BidSupport.hash(key));
        }
    }

    private Path path(String key) {
        if (key == null || !key.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw BidSupport.missing();
        return root.resolve(key);
    }
}
