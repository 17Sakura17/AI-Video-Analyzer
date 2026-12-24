package com.example.server.task;

import com.example.server.dto.*;
import com.example.server.task.VideoTask.*;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

@Repository
public class TaskStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public TaskStore(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    private static final RowMapper<VideoTask> ROW = (rs, i) -> new VideoTask(
            rs.getString("task_id"), rs.getString("task_key"), Kind.valueOf(rs.getString("kind")),
            rs.getLong("user_id"), rs.getString("request_json"),
            new TaskEvent(TaskStatus.State.valueOf(rs.getString("state")), null,
                    rs.getString("message"), TaskStage.valueOf(rs.getString("stage"))),
            rs.getString("result_json"), rs.getInt("attempts"), rs.getInt("send_count"));

    public String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("任务数据无法序列化", e); }
    }

    public <T> T decode(String raw, Class<T> type) {
        if (raw == null) return null;
        try { return json.readValue(raw, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("任务数据损坏", e); }
    }

    public VideoTask create(Kind kind, long user, String key, Object request) {
        return new VideoTask(UUID.randomUUID().toString(), key, kind, user, encode(request),
                new TaskEvent(TaskStatus.State.QUEUED, null, "等待处理", TaskStage.QUEUED), null, 0, 0);
    }

    public void insert(VideoTask task, Long media, String goal) {
        insert(task, media, goal, false);
    }

    void insert(VideoTask task, Long media, String goal, boolean remote) {
        db.update("""
                INSERT INTO video_tasks(task_id,task_key,live_key,kind,user_id,media_id,goal_digest,
                    request_json,state,stage,message,next_send,download_pending)
                VALUES (?,?,?,?,?,?,?,?,'QUEUED','QUEUED',?,CURRENT_TIMESTAMP(3),?)
                """, task.id(), task.key(), task.key(), task.kind().name(), task.user(), media,
                goal == null ? null : AnalysisTaskKeys.goalDigest(goal), task.request(), task.event().message(), remote);
    }

    public VideoTask live(String key) {
        return db.query("SELECT * FROM video_tasks WHERE live_key=?", ROW, key).stream().findFirst().orElse(null);
    }

    public VideoTask latest(long user, long media, String goal) {
        return db.query("""
                SELECT * FROM video_tasks WHERE user_id=? AND media_id=? AND goal_digest=?
                ORDER BY created_at DESC,task_id DESC LIMIT 1
                """, ROW, user, media, AnalysisTaskKeys.goalDigest(goal)).stream().findFirst().orElse(null);
    }

    public VideoTask get(String id) {
        return db.query("SELECT * FROM video_tasks WHERE task_id=?", ROW, id).stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("任务不存在"));
    }

    public VideoTask owned(long user, String id, Kind kind) {
        VideoTask task = get(id);
        if (task.user() != user || task.kind() != kind) throw new NoSuchElementException("任务不存在");
        return task;
    }

    public List<VideoTask> pending() {
        return db.query("""
                SELECT * FROM video_tasks WHERE next_send<=CURRENT_TIMESTAMP(3) ORDER BY next_send LIMIT 32
                """, ROW);
    }

    public boolean claimSend(String id) {
        return db.update("""
                UPDATE video_tasks SET next_send=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(3)),send_count=send_count+1,
                stage=IF(stage='WAITING_DOWNLOAD','QUEUED',stage)
                WHERE task_id=? AND next_send<=CURRENT_TIMESTAMP(3)
                """, id) == 1;
    }

    public void sent(VideoTask task) {
        // Recovery can resend a running task. A late ACK must not defer a newer send or attempt.
        db.update("""
                UPDATE video_tasks SET next_send=TIMESTAMPADD(HOUR,2,CURRENT_TIMESTAMP(3))
                WHERE task_id=? AND stage<>'WAITING_DOWNLOAD' AND send_count=? AND attempts=? AND state IN ('QUEUED','PROCESSING')
                """, task.id(), task.sends() + 1, task.attempts());
    }

    public boolean defer(VideoTask task, int seconds, String message) {
        // The consumer ACKs this envelope. next_send owns another delivery, not a failed attempt.
        return db.update("""
                UPDATE video_tasks SET state='QUEUED',stage='WAITING_DOWNLOAD',message=?,download_reserved=0,
                    next_send=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(3))
                WHERE task_id=? AND kind='IMPORT' AND attempts=? AND state=? AND stage=?
                """, message, seconds, task.id(), task.attempts(), task.event().state().name(),
                task.event().stage().name()) == 1;
    }

    public boolean cancelDownload(long user, String id) {
        return db.update("""
                UPDATE video_tasks SET state='FAILED',stage='FAILED',message='下载已取消',
                    live_key=NULL,next_send=NULL,download_reserved=0,download_pending=FALSE
                WHERE task_id=? AND user_id=? AND kind='IMPORT' AND download_pending=TRUE
                  AND state IN ('QUEUED','PROCESSING') AND stage<>'DOWNLOAD_SAVING'
                """, id, user) == 1;
    }

    public boolean begin(String id, int attempt) {
        return db.update("""
                UPDATE video_tasks SET attempts=?,state='PROCESSING',stage='CONSUMING',message='正在执行',
                download_reserved=0,download_observed=0,download_day=NULL,
                next_send=TIMESTAMPADD(MINUTE,IF(download_pending,2,120),CURRENT_TIMESTAMP(3))
                WHERE task_id=? AND attempts=? AND state IN ('QUEUED','PROCESSING')
                """, attempt, id, attempt - 1) == 1;
    }

    public boolean progress(String id, int attempt, TaskStage stage, String message) {
        return db.update("""
                UPDATE video_tasks SET stage=?,message=? WHERE task_id=? AND attempts=? AND state='PROCESSING'
                """, stage.name(), bounded(message), id, attempt) == 1;
    }

    public boolean finish(VideoTask task, Outcome outcome, String error) {
        boolean failed = outcome == null;
        String state = failed ? "FAILED" : outcome.partial() ? "PARTIAL" : "COMPLETED";
        return db.update("""
                UPDATE video_tasks SET state=?,stage=?,message=?,result_json=?,live_key=?,next_send=NULL,
                download_reserved=0,download_pending=FALSE
                WHERE task_id=? AND attempts=? AND state IN ('QUEUED','PROCESSING')
                """, state, failed ? "FAILED" : "COMPLETED", failed ? bounded(error) : bounded(outcome.message()),
                failed ? null : encode(outcome.value()), failed ? null : task.key(), task.id(), task.attempts()) == 1;
    }

    private static String bounded(String message) {
        return message.length() <= 500 ? message : message.substring(0, 499) + "…";
    }

    public void invalidate(VideoTask task) {
        db.update("UPDATE video_tasks SET live_key=NULL WHERE task_id=? AND state IN ('COMPLETED','PARTIAL')", task.id());
    }
}
