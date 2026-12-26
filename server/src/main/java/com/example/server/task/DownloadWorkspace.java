package com.example.server.task;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Redisson serializes imports. This disk lease also excludes local cleanup and surviving writers. */
@Component
public class DownloadWorkspace {
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(DownloadWorkspace.class);
    private static final Set<Path> BUSY = ConcurrentHashMap.newKeySet();
    private static final String OWNER = ".ava-import";
    private final Path root;
    private final Duration retention;
    private final TaskStore store;
    private final DownloadTraffic traffic;

    public DownloadWorkspace(TaskStore store, DownloadTraffic traffic,
                             @Value("${downloads.directory}") String directory,
                             @Value("${downloads.retention-hours}") long hours) {
        if (directory.isBlank() || hours < 1) throw new IllegalArgumentException("下载目录或保留时间无效");
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.retention = Duration.ofHours(hours);
        this.store = store;
        this.traffic = traffic;
    }

    public Path directory(String id) {
        if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("下载任务标识无效");
        return root.resolve(id);
    }

    // Acquire before begin() advances the attempt and resets download_observed.
    public TaskRunner.Permit tryAcquire(VideoTask task) {
        try { return lock(directory(task.id()), task); }
        catch (IOException e) { throw new UncheckedIOException("下载目录不可用", e); }
    }

    private TaskRunner.Permit lock(Path dir, VideoTask running) throws IOException {
        if (!BUSY.add(dir)) return null;
        FileChannel channel = null;
        boolean handedOff = false;
        try {
            Path marker = dir.resolve(OWNER);
            if (running != null && !Files.exists(dir, NOFOLLOW_LINKS)) {
                Files.createDirectories(root);
                Files.createDirectory(dir);
                Files.createFile(marker);
            }
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
                if (running == null) return null;
                throw new IOException("非本服务创建的下载目录");
            }
            channel = FileChannel.open(marker, WRITE, NOFOLLOW_LINKS);
            if (channel.tryLock() == null || writerAlive(dir)) return null;
            if (running != null) {
                try (var files = Files.list(dir)) {
                    if (files.anyMatch(p -> !Files.isRegularFile(p, NOFOLLOW_LINKS)))
                        throw new IOException("下载目录包含异常文件");
                }
                reconcile(dir, running);
            }
            FileChannel held = channel;
            handedOff = true;
            return () -> release(dir, held, running != null);
        } finally {
            if (!handedOff) {
                try { if (channel != null) channel.close(); }
                finally { BUSY.remove(dir); }
            }
        }
    }

    private void reconcile(Path dir, VideoTask task) throws IOException {
        Path file = dir.resolve("bytes-" + task.attempts());
        if (task.attempts() > 0 && Files.isRegularFile(file, NOFOLLOW_LINKS))
            traffic.reconcile(task, transferred(file));
    }

    public static long transferred(Path file) throws IOException {
        if (Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= 20) {
            try {
                long value = Long.parseLong(Files.readString(file));
                if (value >= 0) return value;
            } catch (NumberFormatException ignored) { }
        }
        throw new IOException("下载计量文件无效");
    }

    public static void recordWriter(Path dir, Process process) throws IOException {
        Files.writeString(dir.resolve(".writer"), process.pid() + " " +
                process.info().startInstant().map(Instant::toEpochMilli).orElse(-1L), NOFOLLOW_LINKS, CREATE, WRITE, TRUNCATE_EXISTING);
    }

    private boolean writerAlive(Path dir) throws IOException {
        Path file = dir.resolve(".writer");
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false;
        String[] data = Files.readString(file).split(" ");
        if (data.length != 2) return false;
        long start = Long.parseLong(data[1]);
        return ProcessHandle.of(Long.parseLong(data[0])).filter(ProcessHandle::isAlive)
                .filter(p -> start < 0 || p.info().startInstant().map(t -> t.toEpochMilli() == start).orElse(true))
                .isPresent();
    }

    private void release(Path dir, FileChannel channel, boolean afterExecution) {
        try {
            try (channel) {
                if (writerAlive(dir)) return;
                VideoTask latest;
                try { latest = store.get(dir.getFileName().toString()); }
                catch (NoSuchElementException orphan) {
                    if (afterExecution || !expired(dir)) return;
                    latest = null;
                }
                // Includes WAITING_DOWNLOAD and PROCESSING / RETRYING, regardless of mtime.
                if (latest != null && (latest.kind() != VideoTask.Kind.IMPORT || !latest.terminal())) return;
                if (latest != null) reconcile(dir, latest);
                try (var files = Files.newDirectoryStream(dir)) {
                    for (Path file : files)
                        if (!file.getFileName().toString().equals(OWNER)) Files.deleteIfExists(file);
                }
            }
            Files.deleteIfExists(dir.resolve(OWNER));
            Files.deleteIfExists(dir);
        } catch (IOException | RuntimeException e) {
            log.warn("download_cleanup_deferred id={} type={}", dir.getFileName(), e.getClass().getSimpleName());
        } finally { BUSY.remove(dir); }
    }

    public void cleanup(String id) {
        try {
            var permit = lock(directory(id), null);
            if (permit != null) permit.close();
        } catch (IOException | RuntimeException e) {
            log.warn("download_cleanup_unavailable id={} type={}", id, e.getClass().getSimpleName());
        }
    }

    private boolean expired(Path dir) throws IOException {
        return Files.getLastModifiedTime(dir, NOFOLLOW_LINKS).toInstant().isBefore(Instant.now().minus(retention));
    }

    @Scheduled(fixedDelayString = "${downloads.cleanup-ms}")
    public void sweep() throws IOException {
        if (!Files.isDirectory(root)) return;
        try (var dirs = Files.newDirectoryStream(root)) {
            for (Path dir : dirs) {
                try {
                    if (Files.isDirectory(dir, NOFOLLOW_LINKS) && Files.isRegularFile(dir.resolve(OWNER), NOFOLLOW_LINKS)
                            && expired(dir)) cleanup(dir.getFileName().toString());
                } catch (java.nio.file.NoSuchFileException removed) { /* Concurrent completion */ }
            }
        }
    }
}
