package com.example.server.task;

import com.example.server.common.ErrorCode;
import com.example.server.dto.*;
import com.example.server.exception.BusinessException;
import com.example.server.service.TaskEventService;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

@Service
public class TaskQueue {
    private static final Logger log = LoggerFactory.getLogger(TaskQueue.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> EXTEND = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('expire',KEYS[1],21600) end
            return 0
            """, Long.class);
    private final TaskStore store;
    private final StringRedisTemplate redis;
    private final RocketMQTemplate mq;
    private final TaskEventService events;
    private final String analysis;
    private final String imports;

    public TaskQueue(TaskStore store, StringRedisTemplate redis, RocketMQTemplate mq, TaskEventService events,
                     @Value("${rocketmq.topic.video-analysis}") String analysis,
                     @Value("${rocketmq.topic.video-import}") String imports) {
        this.store = store;
        this.redis = redis;
        this.mq = mq;
        this.events = events;
        this.analysis = analysis;
        this.imports = imports;
    }

    public VideoTask submit(VideoTask task, Long singleMedia, String goal, Runnable quota) {
        return accept(task, () -> {
            quota.run();
            store.insert(task, singleMedia, goal);
        });
    }

    public VideoTask submitImport(VideoTask task, Runnable transactionalInsert) {
        if (task.kind() != VideoTask.Kind.IMPORT) throw new IllegalArgumentException("需要导入任务");
        return accept(task, transactionalInsert);
    }

    private VideoTask accept(VideoTask task, Runnable insert) {
        VideoTask prior = store.live(task.key());
        if (prior != null) return prior;
        // Short reservation covers admission. SQL also owns a unique key across Redis restarts.
        for (int wait = 0; wait < 40; wait++) {
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(task.activeKey(), task.id(), Duration.ofSeconds(30)))) {
                boolean inserted = false;
                try {
                    prior = store.live(task.key());
                    if (prior != null) return prior;
                    insert.run();
                    inserted = true;
                } catch (DuplicateKeyException raced) {
                    prior = store.live(task.key());
                    if (prior != null) return prior;
                    throw raced;
                } finally {
                    if (!inserted) release(task);
                }
                extend(task);
                send(task);
                return task;
            }
            try { Thread.sleep(25); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待受理被中断", e);
            }
            prior = store.live(task.key());
            if (prior != null) return prior;
        }
        throw new BusinessException(ErrorCode.CONFLICT, "相同任务正在受理，请稍后重试");
    }

    // Durable outbox. The row commits before send. A lost ACK can only resend the same id.
    @Scheduled(fixedDelayString = "${tasks.resend-ms:15000}")
    public void recover() {
        for (var task : store.pending()) send(task);
    }

    private void send(VideoTask task) {
        try {
            if (!store.claimSend(task.id())) return;
            String topic = task.kind() == VideoTask.Kind.ANALYSIS ? analysis : imports;
            var receipt = mq.syncSend(topic, task.envelope());
            if (receipt != null && receipt.getSendStatus() == SendStatus.SEND_OK) store.sent(task);
            else throw new IllegalStateException("MQ 未确认");
        } catch (RuntimeException e) {
            log.warn("task_delivery_pending id={} type={}", task.id(), e.getClass().getSimpleName());
        }
    }

    void extend(VideoTask task) {
        try { redis.execute(EXTEND, List.of(task.activeKey()), task.id()); }
        catch (RuntimeException e) { log.warn("task_reservation_extend_failed id={}", task.id()); }
    }

    void release(VideoTask task) {
        try { redis.execute(RELEASE, List.of(task.activeKey()), task.id()); }
        catch (RuntimeException e) { log.warn("task_reservation_release_failed id={}", task.id()); }
    }

    void defer(VideoTask task, int seconds) {
        String message = "正在排队等待下载，系统会自动继续";
        if (store.defer(task, seconds, message)) {
            extend(task);
            events.publishTask(task.id(), store.get(task.id()).event());
        }
    }

    public void progress(VideoTask task, TaskStage stage, String message) {
        events.publishProgress(task.id(), task.attempts(), new TaskEvent(TaskStatus.State.PROCESSING, null, message, stage));
    }

    public void completed(VideoTask task) {
        try {
            if (task.event().state() != TaskStatus.State.FAILED) {
                // An ACK replay reaches this point only after the worker revalidated the saved media/result.
                if (task.id().equals(redis.opsForValue().get(task.completedKey()))) return;
                redis.opsForValue().set(task.completedKey(), task.id(), Duration.ofDays(7));
            }
        } catch (RuntimeException e) { log.warn("task_marker_write_failed id={}", task.id()); }
        finally { release(task); }
        events.publishTask(task.id(), task.event());
    }
}
