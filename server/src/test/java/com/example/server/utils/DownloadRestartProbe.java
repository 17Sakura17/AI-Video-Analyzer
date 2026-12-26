package com.example.server.utils;

import com.example.server.task.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.Mockito.*;

/** Child JVM for scripts/resume-integration.py. Never used by the application. */
public final class DownloadRestartProbe {
    public static void main(String[] args) throws Exception {
        String id = System.getenv("TEST_ID");
        int attempt = Integer.parseInt(System.getenv("TEST_ATTEMPT"));
        long limit = Long.parseLong(System.getenv("TEST_LIMIT"));
        var meter = mock(DownloadTraffic.Meter.class);
        when(meter.taskId()).thenReturn(id);
        when(meter.attempt()).thenReturn(attempt);
        when(meter.remaining()).thenReturn(limit);
        var observed = new AtomicLong();
        doAnswer(call -> {
            long bytes = call.getArgument(0);
            if (bytes < observed.getAndSet(bytes) || bytes > limit) throw new AssertionError(bytes);
            return null;
        }).when(meter).observe(anyLong());
        doAnswer(call -> {
            long bytes = call.getArgument(0);
            if (bytes < observed.get() || bytes > limit) throw new AssertionError(bytes);
            System.out.println("finished=" + bytes);
            return null;
        }).when(meter).finish(anyLong());
        var task = new VideoTask(id, "local", VideoTask.Kind.IMPORT, 1L, "{}", null, null, attempt - 1, 0);
        var store = mock(TaskStore.class);
        var live = mock(VideoTask.class);
        when(live.kind()).thenReturn(VideoTask.Kind.IMPORT);
        when(store.get(id)).thenReturn(live);
        var workspace = new DownloadWorkspace(store, mock(DownloadTraffic.class), args[0], 24);
        try (var guard = workspace.tryAcquire(task)) {
            if (guard == null) System.exit(4);
            var output = workspace.directory(id).resolve(id + ".mp4");
            var tool = new YtDlpUtils(args[1], "", "", "", "", "", workspace);
            var command = tool.downloadCommand(args[2], output);
            // Test only the loopback server. Preserve the public entry points' URL restrictions.
            // Larger than Python’s buffered writer. Five complete writes are exactly 80% of the sample.
            command.addAll(1, List.of("--proxy", "", "--force-generic-extractor", "--no-resize-buffer",
                    "--buffer-size", "256K", "--fixup", "never"));
            command.set(command.indexOf("-f") + 1, args[3]);
            tool.runDownload(args[2], output, command, meter);
        }
    }
}
