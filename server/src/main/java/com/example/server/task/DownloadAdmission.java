package com.example.server.task;

import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DownloadAdmission {
    private final JdbcTemplate db;
    private final TaskStore store;
    private final RequestQuota quota;
    private final DownloadLimits limits;
    private final RedissonClient locks;
    private final DownloadTraffic traffic;
    private final TransactionTemplate tx;

    public DownloadAdmission(JdbcTemplate db, TaskStore store, RequestQuota quota, DownloadLimits limits,
                             RedissonClient locks, DownloadTraffic traffic, PlatformTransactionManager manager) {
        this.db = db;
        this.store = store;
        this.quota = quota;
        this.limits = limits;
        this.locks = locks;
        this.traffic = traffic;
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void insert(VideoTask task, boolean remote, String collectVideo) {
        tx.executeWithoutResult(status -> {
            if (remote) {
                db.queryForObject("SELECT id FROM download_admission WHERE id=1 FOR UPDATE", Integer.class);
                // A duplicate races here only when the short Redis reservation has expired.
                if (store.live(task.key()) != null)
                    throw new org.springframework.dao.DuplicateKeyException("导入任务已存在");
                db.queryForObject("""
                        SELECT COUNT(*) AS total,COUNT(IF(user_id=?,1,NULL)) AS mine FROM video_tasks
                        WHERE download_pending=TRUE AND state IN ('QUEUED','PROCESSING')
                        """, (rs, row) -> {
                    if (rs.getLong("mine") >= limits.userPending())
                        throw new BusinessException(ErrorCode.RATE_LIMITED, DownloadLimits.USER_LIMIT);
                    if (rs.getLong("total") >= limits.globalPending())
                        throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, DownloadLimits.GLOBAL_LIMIT);
                    return true;
                }, task.user());
                if (!traffic.hasBalance(task.user()))
                    throw new BusinessException(ErrorCode.RATE_LIMITED, DownloadLimits.DAILY_LIMIT);
            }
            store.insert(task, null, null, remote);
            quota.reserve(task, limits, remote, collectVideo);
        });
    }

    public int deferSeconds() { return limits.deferSeconds(); }

    public TaskRunner.Permit tryPermit(VideoTask task) {
        // No fixed lease: Redisson renews the watchdog while the instance is healthy.
        for (int slot = 0; slot < limits.concurrency(); slot++) {
            var lock = locks.getLock("lock:download:" + task.user() + ":" + slot);
            if (lock.tryLock()) return () -> {
                if (lock.isHeldByCurrentThread()) lock.unlock();
            };
        }
        return null;
    }

    public void reused(VideoTask task) {
        // Never refund a retry that already transferred bytes on an earlier attempt.
        if (db.update("""
                UPDATE video_tasks SET download_pending=FALSE,download_reserved=0
                WHERE task_id=? AND attempts=? AND download_pending=TRUE AND download_started=FALSE
                AND state='PROCESSING'
                """, task.id(), task.attempts()) == 1) quota.refundUnusedDownload(task, limits);
    }
}
