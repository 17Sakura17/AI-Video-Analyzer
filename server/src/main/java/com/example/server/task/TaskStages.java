package com.example.server.task;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.function.Supplier;

@Service
public class TaskStages {
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final TaskStore store;

    public TaskStages(JdbcTemplate db, StringRedisTemplate redis, TaskStore store) {
        this.db = db;
        this.redis = redis;
        this.store = store;
    }

    // Keys include all stage inputs and the schema version. Published stages are immutable.
    public <T> T resume(String taskKey, String stage, Class<T> type, Supplier<T> compute) {
        return resume(taskKey, stage, type, compute, value -> true);
    }

    public <T> T resume(String taskKey, String stage, Class<T> type, Supplier<T> compute,
                        java.util.function.Predicate<T> reusable) {
        String cache = "video:stage:" + taskKey + ":" + stage;
        try {
            T hit = store.decode(redis.opsForValue().get(cache), type);
            if (hit != null) return hit;
        } catch (RuntimeException ignored) { /* disposable cache */ }
        var rows = db.queryForList("SELECT payload FROM video_task_stages WHERE task_key=? AND checkpoint_key=?",
                String.class, taskKey, stage);
        T value;
        if (rows.isEmpty()) {
            value = compute.get();
            if (value == null || !reusable.test(value)) return value;
            db.update("""
                    INSERT INTO video_task_stages(task_key,checkpoint_key,payload) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE payload=payload
                    """, taskKey, stage, store.encode(value));
            value = store.decode(db.queryForObject(
                    "SELECT payload FROM video_task_stages WHERE task_key=? AND checkpoint_key=?",
                    String.class, taskKey, stage), type);
        } else value = store.decode(rows.getFirst(), type);
        String payload = store.encode(value);
        Runnable publish = () -> {
            try { redis.opsForValue().set(cache, payload, Duration.ofDays(7)); }
            catch (RuntimeException ignored) { /* SQL is authoritative */ }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { publish.run(); }
            });
        } else publish.run();
        return value;
    }
}
