package com.example.server.task;

import com.example.server.dto.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DownloadWorkspaceTest {
    @TempDir Path root;
    private final String id = UUID.randomUUID().toString();
    private final TaskStore store = mock(TaskStore.class);
    private final DownloadTraffic traffic = mock(DownloadTraffic.class);

    private DownloadWorkspace workspace() {
        return new DownloadWorkspace(store, traffic, root.toString(), 1);
    }

    private VideoTask task(TaskStatus.State state, TaskStage stage) {
        return new VideoTask(id, "key", VideoTask.Kind.IMPORT, 7, "{}",
                new TaskEvent(state, null, "", stage), null, 1, 0);
    }

    @Test void retryRetainsFilesUntilSavedAndReconcilesBeforeNextAttempt() throws Exception {
        var first = workspace();
        var retry = task(TaskStatus.State.PROCESSING, TaskStage.RETRYING);
        when(store.get(id)).thenReturn(retry);
        var dir = first.directory(id);
        try (var lease = first.tryAcquire(retry)) {
            assertNotNull(lease);
            Files.writeString(dir.resolve("video.mp4.part"), "old");
            Files.writeString(dir.resolve("bytes-1"), "80");
            assertNull(workspace().tryAcquire(retry));
        }
        Files.setLastModifiedTime(dir, FileTime.from(Instant.EPOCH));
        first.sweep();
        assertTrue(Files.exists(dir.resolve("video.mp4.part")));
        when(store.get(id)).thenReturn(task(TaskStatus.State.QUEUED, TaskStage.WAITING_DOWNLOAD));
        first.sweep();
        assertTrue(Files.exists(dir));
        try (var lease = workspace().tryAcquire(retry)) {
            assertNotNull(lease);
            verify(traffic).reconcile(retry, 80);
            when(store.get(id)).thenReturn(task(TaskStatus.State.COMPLETED, TaskStage.COMPLETED));
            first.cleanup(id);
            assertTrue(Files.exists(dir));
        }
        assertFalse(Files.exists(dir));
    }

    @Test void cancellationAndFinalFailureCannotDeleteWhileAWriterIsActive() throws Exception {
        var files = workspace();
        var live = task(TaskStatus.State.PROCESSING, TaskStage.CONSUMING);
        var failed = task(TaskStatus.State.FAILED, TaskStage.FAILED);
        when(store.get(id)).thenReturn(live);
        try (var lease = files.tryAcquire(live)) {
            when(store.get(id)).thenReturn(failed);
            files.cleanup(id);
            assertTrue(Files.exists(files.directory(id)));
        }
        assertFalse(Files.exists(files.directory(id)));
        when(store.get(id)).thenReturn(live);
        files.tryAcquire(live).close();
        when(store.get(id)).thenReturn(failed);
        files.cleanup(id);
        assertFalse(Files.exists(files.directory(id)));
    }

    @Test void expiredOrphansOnlyAndFailClosedOnDatabaseFailure() throws Exception {
        var files = workspace();
        assertThrows(IllegalArgumentException.class, () -> files.directory("../foreign"));
        var foreign = Files.createDirectory(root.resolve(UUID.randomUUID().toString()));
        var live = task(TaskStatus.State.PROCESSING, TaskStage.CONSUMING);
        when(store.get(id)).thenReturn(live);
        files.tryAcquire(live).close();
        var dir = files.directory(id);
        when(store.get(id)).thenThrow(new IllegalStateException()).thenThrow(new NoSuchElementException());
        files.sweep();
        assertTrue(Files.exists(dir));
        for (Path d : new Path[]{dir, foreign}) Files.setLastModifiedTime(d, FileTime.from(Instant.EPOCH));
        files.sweep();
        assertTrue(Files.exists(dir));
        files.sweep();
        assertFalse(Files.exists(dir));
        assertTrue(Files.exists(foreign));
    }
}
