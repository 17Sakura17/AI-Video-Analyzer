package com.example.server.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A private, one-plugin directory. Never search the download directory for executable code. */
final class DownloadHook implements AutoCloseable {
    private final Path dir;

    DownloadHook() throws IOException {
        dir = Files.createTempDirectory("ava-yt-");
        try (var resource = DownloadHook.class.getResourceAsStream("/ava_resume.py");
             var zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("ava.zip")))) {
            if (resource == null) throw new IOException("缺少续传组件");
            zip.putNextEntry(new ZipEntry("yt_dlp_plugins/postprocessor/ava_resume.py"));
            resource.transferTo(zip);
            zip.closeEntry();
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    void attach(ProcessBuilder builder, Path output, int attempt) {
        var args = builder.command();
        int configured = args.lastIndexOf("--no-plugin-dirs");
        if (configured < 0) throw new IllegalStateException("必须禁用外部插件目录");
        args.addAll(configured + 1, List.of(
                "--plugin-dirs", dir.toString(), "--use-postprocessor", "AvaResume:when=before_dl"));
        builder.environment().put("AVA_OUTPUT", output.toAbsolutePath().toString());
        builder.environment().put("AVA_ATTEMPT", Integer.toString(attempt));
    }

    @Override public void close() {
        try {
            Files.deleteIfExists(dir.resolve("ava.zip"));
            Files.deleteIfExists(dir);
        } catch (IOException ignored) { /* The OS can reclaim these packaged resources. */ }
    }
}
