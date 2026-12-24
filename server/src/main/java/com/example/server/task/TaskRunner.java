package com.example.server.task;

import com.example.server.dto.*;
import com.example.server.service.AgentLoopService;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.LibraryBudget;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.task.VideoTask.*;
import org.redisson.api.RedissonClient;
import org.slf4j.*;
import org.springframework.stereotype.Service;

import java.util.NoSuchElementException;

@Service
public class TaskRunner {
    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);
    private final TaskStore store;
    private final TaskQueue queue;
    private final RedissonClient locks;

    public interface Permit extends AutoCloseable {
        Permit FREE = () -> {};
        @Override void close();
    }

    public interface Handler {
        default Permit tryPermit(VideoTask task) { return Permit.FREE; }
        default int deferSeconds() { return 5; }
        Outcome execute(VideoTask task) throws Exception;
        default void failed(VideoTask task, Throwable error) {}
        default boolean reusable(VideoTask task) { return true; }
        default String lockKey(VideoTask task) { return "lock:analysis:" + task.key(); }
    }

    public TaskRunner(TaskStore store, TaskQueue queue, RedissonClient locks) {
        this.store = store;
        this.queue = queue;
        this.locks = locks;
    }

    public void consume(Message msg, Kind kind, int maxAttempts, Handler handler) {
        if (msg == null || msg.taskId() == null || msg.taskKey() == null) {
            log.warn("invalid_task_envelope kind={}", kind);
            return;
        }
        VideoTask before;
        try { before = store.get(msg.taskId()); }
        catch (NoSuchElementException missing) { log.warn("unknown_task kind={}", kind); return; }
        if (before.kind() != kind || !before.key().equals(msg.taskKey())) return;
        var lock = locks.getLock(handler.lockKey(before));
        try {
            if (kind == Kind.IMPORT) {
                if (!lock.tryLock()) {
                    // A different import type can hold the same video lock. Never requeue a running duplicate.
                    if (before.event().state() == TaskStatus.State.QUEUED
                            || before.event().stage() == TaskStage.RETRYING)
                        queue.defer(before, handler.deferSeconds());
                    return;
                }
            } else lock.lockInterruptibly();
            try {
                var task = store.get(msg.taskId());
                if (task.terminal()) {
                    if (task.event().state() == TaskStatus.State.FAILED || handler.reusable(task)) queue.completed(task);
                    else { store.invalidate(task); queue.release(task); }
                    return;
                }
                if (task.attempts() >= maxAttempts) {
                    fail(task, handler, new IllegalStateException("执行中断，重试已耗尽"));
                    return;
                }
                try (Permit permit = kind == Kind.IMPORT ? handler.tryPermit(task) : Permit.FREE) {
                    if (permit == null) {
                        queue.defer(task, handler.deferSeconds());
                        return;
                    }
                    if (!store.begin(task.id(), task.attempts() + 1)) return;
                    task = store.get(task.id());
                    if (task.terminal()) return;
                    queue.extend(task);
                    Outcome result;
                    try {
                        result = handler.execute(task);
                    } catch (Exception error) {
                        if (task.attempts() >= maxAttempts || permanent(error)) {
                            fail(task, handler, error);
                            return;
                        }
                        queue.progress(task, TaskStage.RETRYING, "执行遇到临时错误，等待重试");
                        throw new IllegalStateException("任务等待重试 " + task.id(), error);
                    }
                    if (lock.isHeldByCurrentThread() && store.finish(task, result, null))
                        queue.completed(store.get(task.id()));
                }
            } finally {
                if (lock.isHeldByCurrentThread()) lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("获取任务锁被中断", e);
        }
    }

    private void fail(VideoTask task, Handler handler, Throwable error) {
        String reason = "执行失败，重试机会已用完，请稍后重新提交";
        Throwable cause = error;
        for (int i = 0; i < 16 && cause != null; i++, cause = cause.getCause()) {
            if (cause instanceof DeepSeekUtils.InvalidLibraryReply) break;
            if (cause instanceof Rejected) { reason = cause.getMessage(); break; }
            if (cause instanceof SecurityException || cause instanceof NoSuchElementException) {
                reason = "素材已移除或授权已变更"; break;
            }
            if (budgetExceeded(cause)) { reason = "分析预算已耗尽"; break; }
            if (cause instanceof IllegalArgumentException) { reason = "输入无效或缺少所需的授权证据"; break; }
        }
        if (!store.finish(task, null, reason)) return;
        try {
            queue.completed(store.get(task.id()));
        } finally {
            try { handler.failed(task, error); }
            catch (RuntimeException e) { log.error("failure_ledger_error id={}", task.id(), e); }
        }
    }

    public static class Rejected extends IllegalArgumentException {
        public Rejected(String message) { super(message); }
    }

    private static boolean budgetExceeded(Throwable error) {
        return error instanceof AgentLoopService.BudgetExceededException
                || error instanceof LibraryBudget.Exhausted
                || error instanceof AgentExecutionBudget.DeadlineExceededException;
    }

    public static boolean permanent(Throwable error) {
        for (int i = 0; i < 16 && error != null; i++, error = error.getCause()) {
            // A model JSON conversion error is not a bad client request.
            if (error instanceof DeepSeekUtils.InvalidLibraryReply) return false;
            if (error instanceof IllegalArgumentException || error instanceof SecurityException
                    || error instanceof NoSuchElementException || budgetExceeded(error))
                return true;
        }
        return false;
    }
}
