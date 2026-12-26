package com.example.server.task;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/** A rolling byte reservation per physical attempt. Only observed bytes enter the daily ledger. */
@Service
public class DownloadTraffic {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final long BLOCK = 4L * 1024 * 1024;
    private final JdbcTemplate db;
    private final DownloadLimits limits;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public DownloadTraffic(JdbcTemplate db, DownloadLimits limits, PlatformTransactionManager manager) {
        this(db, limits, manager, Clock.systemUTC());
    }

    DownloadTraffic(JdbcTemplate db, DownloadLimits limits, PlatformTransactionManager manager, Clock clock) {
        this.db = db;
        this.limits = limits;
        this.clock = clock.withZone(BEIJING);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    boolean hasBalance(long user) {
        return used(user, LocalDate.now(clock)) < limits.dailyBytes();
    }

    private long used(long user, LocalDate day) {
        return db.queryForObject("""
                SELECT COALESCE(SUM(used_bytes),0) FROM download_daily WHERE user_id=? AND billing_day=?
                """, Long.class, user, day);
    }

    public Meter open(VideoTask task) {
        var meter = new Meter(task);
        meter.update(0, Phase.OPEN);
        return meter;
    }

    // The native counter may be ahead of the last SQL heartbeat after a JVM crash.
    void reconcile(VideoTask task, long bytes) {
        if (bytes > 0) tx.executeWithoutResult(status -> settle(task, bytes, Phase.RECOVER));
    }

    private enum Phase { OPEN, PROGRESS, SUCCESS, STOP, RECOVER }
    private record Grant(long remaining, boolean cancelled) {}

    public final class Meter implements AutoCloseable {
        private final VideoTask task;
        private long observed;
        private long remaining;
        private boolean closed;

        private Meter(VideoTask task) { this.task = task; }

        public String taskId() { return task.id(); }
        public int attempt() { return task.attempts(); }
        public long remaining() { return remaining; }
        public void observe(long bytes) { update(bytes, Phase.PROGRESS); }
        public void finish(long bytes) { update(bytes, Phase.SUCCESS); }
        public void stop(long bytes) { if (!closed) update(bytes, Phase.STOP); }
        @Override public void close() { stop(observed); }

        private void update(long bytes, Phase phase) {
            if (closed || bytes < observed) throw new IllegalStateException("下载计量状态异常");
            observed = bytes;
            var grant = tx.execute(status -> settle(task, bytes, phase));
            remaining = grant.remaining();
            closed = phase == Phase.SUCCESS || phase == Phase.STOP;
            // Throw only AFTER commit: failed or oversized transfers still consumed bandwidth.
            if (phase == Phase.STOP) return;
            if (grant.cancelled()) throw new TaskRunner.Rejected("下载已取消");
            // A redelivery may only need to persist a verified local copy at zero cost.
            // YtDlpUtils separately requires a positive balance before launching any download.
            if (remaining < 0 || (remaining == 0 && phase == Phase.OPEN && task.attempts() <= 1))
                throw new TaskRunner.Rejected(DownloadLimits.DAILY_LIMIT);
        }
    }

    private Grant settle(VideoTask task, long bytes, Phase phase) {
        LocalDate day = LocalDate.now(clock);
        long user = task.user();
        // Serialize the daily balance, including rollover and concurrent execution slots.
        db.update("""
                INSERT INTO download_daily(user_id,billing_day) VALUES (?,?)
                ON DUPLICATE KEY UPDATE used_bytes=used_bytes
                """, user, day);
        var row = db.queryForMap("""
                SELECT attempts,state,download_pending+0 AS pending,download_observed FROM video_tasks
                WHERE task_id=? AND user_id=? AND kind='IMPORT' FOR UPDATE
                """, task.id(), user);
        if (((Number) row.get("attempts")).intValue() != task.attempts())
            return new Grant(0, true); // stale worker cannot touch a new attempt's reservation
        boolean cancelled = !"PROCESSING".equals(row.get("state")) || ((Number) row.get("pending")).intValue() == 0;
        long delta = bytes - ((Number) row.get("download_observed")).longValue();
        if (phase == Phase.RECOVER && delta <= 0) return new Grant(0, cancelled);
        if (delta < 0) throw new IllegalStateException("下载计量回退");
        if (delta > 0) db.update("""
                UPDATE download_daily SET used_bytes=used_bytes+? WHERE user_id=? AND billing_day=?
                """, delta, user, day);
        if (phase == Phase.RECOVER) {
            db.update("UPDATE video_tasks SET download_observed=?,download_reserved=0 WHERE task_id=? AND attempts=?",
                    bytes, task.id(), task.attempts());
            return new Grant(0, cancelled);
        }
        long others = db.queryForObject("""
                SELECT COALESCE(SUM(download_reserved),0) FROM video_tasks
                WHERE download_pending=TRUE AND state='PROCESSING' AND user_id=? AND download_day=? AND task_id<>?
                """, Long.class, user, day, task.id());
        long remaining = limits.dailyBytes() - used(user, day) - others;
        boolean saving = !cancelled && phase == Phase.SUCCESS && remaining >= 0;
        long reserved = cancelled || phase == Phase.STOP || saving ? 0 :
                Math.min(Math.max(0, remaining), Math.min(BLOCK, Math.max(1, limits.dailyBytes()/limits.concurrency())));
        db.update("""
                UPDATE video_tasks SET download_started=TRUE,download_day=?,download_observed=?,download_reserved=?,
                    stage=IF(?,'DOWNLOAD_SAVING',stage),message=IF(?,'下载结束，正在保存原片',message),
                    next_send=IF(state='PROCESSING',TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP(3)),next_send)
                WHERE task_id=? AND attempts=?
                """, day, bytes, reserved, saving, saving, task.id(), task.attempts());
        return new Grant(remaining, cancelled);
    }
}
