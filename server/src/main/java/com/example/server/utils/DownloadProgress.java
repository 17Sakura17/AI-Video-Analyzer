package com.example.server.utils;

import com.example.server.task.DownloadWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Consumes yt-dlp machine-readable counters, never persists URLs or cookie-bearing logs. */
final class DownloadProgress {
    static final String TEMPLATE = "download:AVA_BYTES\t%(info.format_id)s\t%(progress.filename)s\t%(progress.downloaded_bytes)s";
    private final Map<String, Long> streams = new HashMap<>();
    private volatile long transferred;
    private long highWater;
    private Path counter;
    private long previous;

    DownloadProgress() {}

    DownloadProgress(Path output, int attempt) {
        counter = output.resolveSibling("bytes-" + attempt);
        previous = onDisk(output);
    }

    long previous() { return previous; }
    volatile boolean unavailable;
    volatile boolean sizeRejected;
    volatile boolean readFailed;

    // Single writer (process pipe). HLS fragment counters are cumulative within each output.
    void accept(String line) {
        if (!line.startsWith("AVA_BYTES\t")) {
            if (line.contains("Video unavailable") || line.contains("Private video")) unavailable = true;
            if (line.contains("max-filesize") || line.contains("larger than max")) sizeRejected = true;
            return;
        }
        int end = line.lastIndexOf('\t');
        if (end <= 10) return;
        long value;
        try { value = Long.parseLong(line.substring(end + 1).trim()); }
        catch (NumberFormatException missing) { return; }
        if (value < 0) return;
        String stream = line.substring(10, end);
        Long previous = streams.put(stream, value);
        // A reset after a failed stream is a fresh transfer. Repeated final updates cost zero.
        transferred = Math.addExact(transferred, previous == null || value < previous ? value : value - previous);
    }

    long bytes(Path output) {
        // Native reads have an attempt-local counter independent of yt-dlp's cumulative progress.
        // Recheck after surveying files so the first response cannot race the fallback.
        long fallback = Math.max(transferred, onDisk(output));
        if (counter != null && Files.exists(counter)) {
            try { return DownloadWorkspace.transferred(counter); }
            catch (IOException e) { throw new IllegalStateException("无法读取下载计量", e); }
        }
        highWater = Math.max(highWater, Math.max(0, fallback - previous));
        return highWater;
    }

    private long onDisk(Path output) {
        // A silent downloader can still create .part / separate format files. Merging is local I/O.
        String prefix = output.getFileName().toString().replaceFirst("[.]mp4$", "");
        var tracks = new HashMap<String, Long>();
        long assembled = 0;
        try (var files = Files.newDirectoryStream(output.getParent(), prefix + ".*")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                try {
                    if (file.equals(output)) assembled = Files.size(file);
                    else if (name.endsWith(".part") || name.contains(".part-Frag")
                            || name.matches(".*[.]f[^.]+[.](mp4|m4a|webm|mkv)$"))
                        // Renaming a part file or appending a fragment briefly exposes two copies.
                        tracks.merge(name.replaceFirst("[.]part.*$", ""), Files.size(file), Math::max);
                } catch (java.nio.file.NoSuchFileException renamed) { /* next observation */ }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法核对下载临时文件", e);
        }
        long inputs = tracks.values().stream().mapToLong(Long::longValue).sum();
        return transferred == 0 ? Math.max(inputs, assembled) : inputs;
    }
}
