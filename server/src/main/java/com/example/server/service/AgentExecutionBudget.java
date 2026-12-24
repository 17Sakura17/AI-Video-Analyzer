package com.example.server.service;

import java.util.concurrent.TimeUnit;

/**
 * Carries the current Agent deadline through the synchronous orchestration thread.
 * Model calls use the remaining time as their own timeout, so a slow provider cannot
 * silently run past the task budget.
 */
public final class AgentExecutionBudget {

    private record Limits(long deadlineNanos, LibraryBudget library) {}
    private static final ThreadLocal<Limits> CURRENT = new ThreadLocal<>();

    private AgentExecutionBudget() {
    }

    public static Scope open(long maxDurationMs) {
        // The PEC loop opens a nested deadline without resetting its library's reservations.
        return open(maxDurationMs, library());
    }

    static Scope open(long maxDurationMs, LibraryBudget library) {
        if (maxDurationMs < 1) throw new IllegalArgumentException("Agent 执行时长预算必须大于 0");
        Limits previous = CURRENT.get();
        long requested = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxDurationMs);
        long deadline = previous == null ? requested : Math.min(previous.deadlineNanos(), requested);
        CURRENT.set(new Limits(deadline, library));
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    public static LibraryBudget library() {
        Limits limits = CURRENT.get();
        return limits == null ? null : limits.library();
    }

    public static long remainingMillis() {
        Limits limits = CURRENT.get();
        if (limits == null) return Long.MAX_VALUE;
        long remainingNanos = limits.deadlineNanos() - System.nanoTime();
        if (remainingNanos <= 0) throw new DeadlineExceededException("Agent 已耗尽执行时长预算");
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    public static void check(String stage) {
        try {
            remainingMillis();
        } catch (DeadlineExceededException e) {
            throw new DeadlineExceededException(stage + " 后终止：" + e.getMessage());
        }
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static class DeadlineExceededException extends IllegalStateException {
        public DeadlineExceededException(String message) {
            super(message);
        }
    }
}
