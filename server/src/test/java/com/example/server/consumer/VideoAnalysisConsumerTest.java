package com.example.server.consumer;

import com.example.server.dto.*;
import com.example.server.service.AnalysisWorker;
import com.example.server.task.*;
import org.junit.jupiter.api.*;
import org.redisson.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VideoAnalysisConsumerTest {
    final AnalysisWorker worker = mock(AnalysisWorker.class);
    final TaskStore store = mock(TaskStore.class);
    final TaskQueue queue = mock(TaskQueue.class);
    final RedissonClient redisson = mock(RedissonClient.class);
    final RLock lock = mock(RLock.class);
    final VideoAnalysisConsumer consumer = new VideoAnalysisConsumer(new TaskRunner(store,queue,redisson),worker);

    VideoTask task(int attempt, TaskStatus.State state) {
        return new VideoTask("id", "key", VideoTask.Kind.ANALYSIS, 3, "{}",
                TaskEvent.of(TaskStatus.of(state, "test"), TaskStage.CONSUMING), null, attempt, 1);
    }

    @BeforeEach void prepare() {
        when(worker.lockKey(any())).thenCallRealMethod();
        when(worker.reusable(any())).thenReturn(true);
        when(redisson.getLock("lock:analysis:key")).thenReturn(lock);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
    }

    @Test void rechecksCompletionUnderLockAndNeverRunsTwice() throws Exception {
        var before = task(0, TaskStatus.State.QUEUED);
        var after = task(1, TaskStatus.State.COMPLETED);
        when(store.get("id")).thenReturn(before, after);
        consumer.onMessage(before.envelope());
        var ordered = inOrder(store, lock, queue);
        ordered.verify(store).get("id");
        ordered.verify(lock).lockInterruptibly();
        ordered.verify(store).get("id");
        ordered.verify(queue).completed(after);
        ordered.verify(lock).unlock();
        verify(worker, never()).execute(any());
    }

    @Test void interruptionKeepsReservationAndNeverUnlocksAnotherOwner() throws Exception {
        var task = task(0, TaskStatus.State.QUEUED);
        when(store.get("id")).thenReturn(task);
        doThrow(new InterruptedException()).when(lock).lockInterruptibly();
        try {
            assertThrows(IllegalStateException.class, () -> consumer.onMessage(task.envelope()));
            assertTrue(Thread.currentThread().isInterrupted());
            verifyNoInteractions(queue);
            verify(lock,never()).unlock();
        } finally { Thread.interrupted(); }
    }

    @Test void transientFailureRetainsReservationAndUnlocks() {
        var before = task(0, TaskStatus.State.QUEUED);
        var running = task(1, TaskStatus.State.PROCESSING);
        when(store.get("id")).thenReturn(before, before, running);
        when(store.begin("id",1)).thenReturn(true);
        when(worker.execute(running)).thenThrow(new IllegalStateException("missing revision"));
        assertThrows(IllegalStateException.class, () -> consumer.onMessage(before.envelope()));
        verify(queue).progress(eq(running), eq(TaskStage.RETRYING), anyString());
        verify(store,never()).finish(any(), any(), any());
        verify(lock).unlock();
    }

    @Test void exhaustionPersistsFailureAndReleasesLockEvenOnNotificationFailure() {
        var task = task(3, TaskStatus.State.PROCESSING);
        when(store.get("id")).thenReturn(task);
        when(store.finish(eq(task), isNull(), anyString())).thenReturn(true);
        doThrow(new IllegalStateException()).when(queue).completed(task);
        assertThrows(IllegalStateException.class, () -> consumer.onMessage(task.envelope()));
        verify(store).finish(eq(task),isNull(),anyString());
        verify(worker).failed(eq(task),any());
        verify(lock).unlock();
    }

    @Test void badModelPayloadMayRetryButAuthorizationAndUserErrorsCannot() {
        var invalid = new com.example.server.utils.DeepSeekUtils.InvalidLibraryReply(new IllegalArgumentException());
        assertFalse(TaskRunner.permanent(new java.util.concurrent.CompletionException(invalid)));
        assertTrue(TaskRunner.permanent(new IllegalArgumentException()));
        assertTrue(TaskRunner.permanent(new SecurityException()));
    }

    @Test void wrongKeyOrKindCannotExecute() {
        when(store.get("id")).thenReturn(task(0, TaskStatus.State.QUEUED));
        consumer.onMessage(new VideoTask.Message("id", "different"));
        verifyNoInteractions(worker, redisson, queue);
    }
}
