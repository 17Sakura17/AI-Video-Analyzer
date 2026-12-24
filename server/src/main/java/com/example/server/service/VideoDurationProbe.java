package com.example.server.service;

import com.example.server.utils.MinioUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@Component
class VideoDurationProbe {
    private final MinioUtils storage;
    private final String executable;

    VideoDurationProbe(MinioUtils storage, @Value("${tool.ffmpeg.dir:}") String dir) {
        this.storage = storage;
        executable = dir.isBlank() ? "ffprobe" : Path.of(dir, "ffprobe").toString();
    }

    long durationMs(String source, long timeoutMs) {
        if (!storage.isManagedFile(source)) return 0;
        try {
            Process process = new ProcessBuilder(executable, "-v", "error", "-show_entries", "format=duration",
                    "-of", "default=nw=1:nk=1", storage.readableSource(source))
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return 0;
                double seconds = Double.parseDouble(new String(process.getInputStream().readNBytes(64)).trim());
                return Double.isFinite(seconds) ? (long) Math.ceil(seconds * 1000) : 0;
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Never log signed media URLs.
        }
        return 0;
    }
}
