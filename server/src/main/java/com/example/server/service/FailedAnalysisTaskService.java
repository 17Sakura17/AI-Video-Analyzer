package com.example.server.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.example.server.entity.FailedAnalysisTask;
import com.example.server.task.*;
import com.example.server.mapper.FailedAnalysisTaskMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

@Service
public class FailedAnalysisTaskService {

    private static final Logger log = LoggerFactory.getLogger(FailedAnalysisTaskService.class);
    private static final String STATUS_FAILED = "FAILED";
    private static final String STATUS_REQUEUED = "REQUEUED";
    private static final Pattern BEARER_SECRET = Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern NAMED_SECRET = Pattern.compile(
            "(?i)((?:api[-_ ]?key|token|secret)\\s*[=:]\\s*)[^\\s,;]{8,}");
    private static final Pattern PREFIXED_SECRET = Pattern.compile(
            "(?i)sk-[A-Za-z0-9_-]{16,}");

    private final FailedAnalysisTaskMapper taskMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final AnalysisDispatchService dispatch;
    private final TaskStore store;
    private final String deadTopic;

    public FailedAnalysisTaskService(FailedAnalysisTaskMapper taskMapper, RocketMQTemplate rocketMQTemplate,
            AnalysisDispatchService dispatch, TaskStore store,
            @Value("${rocketmq.topic.video-analysis-dead}") String deadTopic) {
        this.taskMapper = taskMapper;
        this.rocketMQTemplate = rocketMQTemplate;
        this.dispatch = dispatch;
        this.store = store;
        this.deadTopic = deadTopic;
    }

    public void record(VideoTask failed, Throwable error) {
        var request = store.decode(failed.request(), AnalysisDispatchService.Request.class);
        Throwable root = rootCause(error);
        FailedAnalysisTask task = new FailedAnalysisTask();
        task.setMediaId(request.media());
        task.setAction("VIDEO_TASK");
        task.setMode("DYNAMIC");
        task.setContentHash(failed.key());
        task.setVideoTaskId(failed.id());
        task.setUserGoal(column(request.goal(), "(无目标)", 500));
        task.setAttemptCount(failed.attempts());
        task.setErrorType(column(root.getClass().getSimpleName(), "UnknownError", 128));
        task.setErrorMessage(sanitizeError(root.getMessage()));
        task.setStatus(STATUS_FAILED);
        task.setCreatedAt(LocalDateTime.now());
        task.setUpdatedAt(LocalDateTime.now());
        taskMapper.insert(task);
        rocketMQTemplate.convertAndSend(deadTopic, failed.envelope());
    }

    /** 补齐 NOT NULL 列并截断到列宽，避免台账写入因缺字段或超长而失败。 */
    private String column(String value, String fallback, int maxLength) {
        String text = value == null || value.isBlank() ? fallback : value;
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    public List<FailedAnalysisTask> latest() {
        return taskMapper.selectList(new QueryWrapper<FailedAnalysisTask>()
                .orderByDesc("id")
                .last("LIMIT 100"));
    }

    public void replay(Long id) {
        FailedAnalysisTask task = taskMapper.selectById(id);
        if (task == null) throw new NoSuchElementException("失败任务不存在");
        if (!STATUS_FAILED.equals(task.getStatus())) {
            throw new IllegalArgumentException("该失败任务已经重放");
        }
        if (!"VIDEO_TASK".equals(task.getAction())) throw new IllegalArgumentException("旧版失败任务请从原视频重新提交");
        dispatch.replay(task.getVideoTaskId());
        task.setStatus(STATUS_REQUEUED);
        task.setUpdatedAt(LocalDateTime.now());
        if (taskMapper.updateById(task) != 1) throw new IllegalStateException("失败任务重放台账更新失败");
    }

    private Throwable rootCause(Throwable error) {
        Throwable current = error;
        for (int i = 0; i < 16 && current.getCause() != null && current.getCause() != current; i++) {
            current = current.getCause();
        }
        return current;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) return value;
        return value.substring(0, maxLength);
    }

    private String sanitizeError(String value) {
        if (value == null) return null;
        String sanitized = BEARER_SECRET.matcher(value).replaceAll("$1****");
        sanitized = NAMED_SECRET.matcher(sanitized).replaceAll("$1****");
        sanitized = PREFIXED_SECRET.matcher(sanitized).replaceAll("****");
        return truncate(sanitized, 1_000);
    }
}
