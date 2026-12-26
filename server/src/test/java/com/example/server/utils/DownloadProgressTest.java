package com.example.server.utils;

import com.example.server.task.DownloadLimits;
import com.example.server.task.DownloadTraffic.Meter;
import com.example.server.task.TaskRunner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DownloadProgressTest {
    @TempDir Path dir;

    @Test void priorBytesDoNotCountButRangeRefusalCountsTheWholeResponse() throws Exception {
        var output = dir.resolve("task.mp4");
        Files.write(dir.resolve("task.mp4.part"), new byte[80]);
        var progress = new DownloadProgress(output, 2);
        assertEquals(80,progress.previous());
        assertEquals(0,progress.bytes(output));
        progress.accept("AVA_BYTES\t137\tvideo\t100");
        Files.writeString(dir.resolve("bytes-2"), "20");
        assertEquals(20,progress.bytes(output));
        Files.writeString(dir.resolve("bytes-2"), "100");
        assertEquals(100,progress.bytes(output));
        assertEquals(100,progress.bytes(output));
    }

    @Test void fragmentsAndSeparateTracksAreCountedOnceEvenWhenMerged() throws Exception {
        var output = dir.resolve("job.mp4");
        var progress = new DownloadProgress();
        progress.accept("AVA_BYTES\t137\tvideo\t40");
        progress.accept("AVA_BYTES\t137\tvideo\t75");
        progress.accept("AVA_BYTES\t137\tvideo\t75");
        progress.accept("AVA_BYTES\t140\taudio\tNA");
        progress.accept("AVA_BYTES\t140\taudio\t10");
        progress.accept("AVA_BYTES\t140\taudio\t2"); // fresh transfer
        progress.accept("AVA_BYTES\t140\taudio\t15");
        Files.write(output, new byte[107]);
        assertEquals(100, progress.bytes(output));
        Files.delete(output);
        assertEquals(100, progress.bytes(output));
    }

    @Test void fallbackIgnoresFragmentCopiesButCountsIndependentTracks() throws Exception {
        var output = dir.resolve("job.mp4");
        var progress = new DownloadProgress();
        Files.write(dir.resolve("job.f137.mp4.part"), new byte[75]);
        Files.write(dir.resolve("job.f137.mp4.part-Frag2"), new byte[10]);
        Files.write(dir.resolve("job.f140.m4a"), new byte[20]);
        assertEquals(95, progress.bytes(output));
        Files.move(dir.resolve("job.f137.mp4.part"), dir.resolve("job.f137.mp4"));
        Files.write(output, new byte[90]);
        assertEquals(95, progress.bytes(output));
    }

    @Test @EnabledOnOs(OS.LINUX)
    void unknownSizeStopsProcessBeforeTerminalCleanup() throws Exception {
        var tool = new YtDlpUtils("unused", "", "", "", "", "", null);
        var output = dir.resolve("job.mp4");
        var sibling = Files.write(dir.resolve("other.mp4.part"), new byte[15]);
        var meter = mock(Meter.class);
        when(meter.remaining()).thenReturn(100L);
        doThrow(new TaskRunner.Rejected(DownloadLimits.DAILY_LIMIT))
                .when(meter).observe(longThat(n -> n > 100));
        var command = new ArrayList<>(List.of("sh", "-c",
                "head -c 101 /dev/zero > \"$1.part\"; sleep 12", "fixture", output.toString(),
                "--no-plugin-dirs", "--max-filesize", "2048M"));
        assertTimeout(Duration.ofSeconds(6), () -> {
            var failure = assertThrows(TaskRunner.Rejected.class,
                    () -> tool.runDownload("https://example.org/a", output, command, meter));
            assertEquals(DownloadLimits.DAILY_LIMIT, failure.getMessage());
        });
        verify(meter).stop(101L);
        verify(meter, never()).finish(anyLong());
        assertEquals(101, Files.size(dir.resolve("job.mp4.part")));
        assertEquals(15, Files.size(sibling));
    }

    @Test @EnabledIfEnvironmentVariable(named="IT_YTDLP", matches=".+")
    void realDownloaderWithControlledLocalMediaAndSizeLimit() throws Exception {
        var data = Files.readAllBytes(Path.of("../client/public/lessons/once.mp4"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test.mp4", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "video/mp4");
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/test.mp4";
            var tool = new YtDlpUtils(System.getenv("IT_YTDLP"), "", "", "", "", "", null);
            for (long limit : new long[]{2L * data.length, 1024L}) {
                var file = dir.resolve("fixture-" + limit + ".mp4");
                var meter = mock(Meter.class);
                when(meter.remaining()).thenReturn(limit);
                // Test process I/O directly, leaving the public entry point's loopback ban in force.
                var command = tool.downloadCommand(url, file);
                command.addAll(1, List.of("--proxy", "", "--force-generic-extractor"));
                command.set(command.indexOf("-f") + 1, "best");
                if (limit >= data.length) {
                    assertEquals(data.length, tool.runDownload(url, file, command, meter).length());
                    verify(meter).finish(data.length);
                } else {
                    var failure = assertThrows(TaskRunner.Rejected.class,
                            () -> tool.runDownload(url, file, command, meter));
                    assertEquals(DownloadLimits.DAILY_LIMIT, failure.getMessage());
                    assertFalse(Files.exists(file));
                }
            }
        } finally { server.stop(0); }
    }
}
