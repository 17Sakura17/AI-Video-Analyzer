package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.source.ApprovedSources;
import com.example.server.task.*;
import com.example.server.utils.AnalysisTaskKeys;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.NoSuchElementException;

@Service
public class AnalysisDispatchService {
    public record Request(Long library, VideoLibraryService.Question question, AgentFeedback revision) {
        public long media() { return question.mediaIds().getFirst(); }
        public String goal() { return question.question(); }
    }
    public record Receipt(String taskId, TaskEvent event) {}
    private final AnalysisVersions versions;
    private final TaskStore store;
    private final TaskQueue queue;
    private final RequestQuota quota;
    private final MediaService media;
    private final ApprovedSources approved;
    private final VideoLibraryService libraries;

    public AnalysisDispatchService(TaskStore store, TaskQueue queue, RequestQuota quota, MediaService media,
                                   ApprovedSources approved, VideoLibraryService libraries, AnalysisVersions versions) {
        this.versions = versions;
        this.store = store;
        this.queue = queue;
        this.quota = quota;
        this.media = media;
        this.approved = approved;
        this.libraries = libraries;
    }

    public void requireAiQuota(Long userId) { quota.analysis(userId); }

    public VideoTask submit(MediaFile file, String goal, AgentFeedback revision) {
        return submit(file.getUserId(), new Request(null,
                new VideoLibraryService.Question(List.of(file.getId()), goal), revision));
    }

    public VideoTask submit(long user, Request request) {
        String key = key(user, request);
        var task = store.create(VideoTask.Kind.ANALYSIS, user, key, request);
        return queue.submit(task, request.library() == null ? request.media() : null, request.goal(),
                () -> quota.analysis(user));
    }

    String snapshot(long id) { return approved.version(id, SourcePlan.allOnline()); }

    String key(long user, Request request) {
        return key(user, request, versions.task());
    }

    private String key(long user, Request request, String taskVersion) {
        if (request.library() != null)
            return libraries.select(user, request.library(), request.question(), taskVersion).key();
        var file = media.requireOwnedMedia(request.media(), user);
        if (!"COMPLETED".equals(file.getStatus())) throw new IllegalArgumentException("原片未就绪");
        String hash = AnalysisTaskKeys.normalizeContentHash(file.getId(), file.getContentHash());
        var revision = request.revision();
        String correction = revision == null ? "" : store.encode(List.of(revision.goal(), revision.normalized().correctedTasks(),
                java.util.Objects.toString(revision.comment(), "")));
        // Media ownership and citation ids are part of the result's permission boundary.
        return AnalysisTaskKeys.goalDigest(store.encode(List.of(taskVersion, user, file.getId(), hash,
                snapshot(file.getId()), request.goal(), correction)));
    }

    public Request validate(VideoTask task) {
        Request request = store.decode(task.request(), Request.class);
        if (task.key().equals(key(task.user(), request))) return request;
        // 旧版本仅允许读取终态，仍按当前归属、成员、来源授权和快照重算原键。
        if (task.terminal() && task.key().equals(key(task.user(), request, versions.previousTask()))) return request;
        throw new TaskRunner.Rejected("素材、成员或资料授权已变更，请重新提交");
    }

    public VideoTask single(long user, long mediaId, String goal, String taskId) {
        media.requireOwnedMedia(mediaId, user);
        var task = taskId == null || taskId.isBlank() ? store.latest(user, mediaId, goal)
                : store.owned(user, taskId, VideoTask.Kind.ANALYSIS);
        if (task == null) return null;
        var request = store.decode(task.request(), Request.class);
        if (request.library() != null || request.media() != mediaId || !goal.equals(request.goal()))
            throw new NoSuchElementException("任务不存在");
        if (task.event().state() != TaskStatus.State.FAILED) validate(task);
        return task;
    }

    public AnalysisScope scope(long user, long mediaId, String goal, String taskId) {
        if (goal == null) return AnalysisScope.HISTORY;
        VideoTask task = single(user, mediaId, goal, taskId);
        return task == null ? AnalysisScope.HISTORY : new AnalysisScope(task.key(), task.id(), null);
    }

    public VideoTask replay(String id) {
        VideoTask task = store.get(id);
        if (task.kind() != VideoTask.Kind.ANALYSIS || task.event().state() != TaskStatus.State.FAILED)
            throw new IllegalArgumentException("任务不可重放");
        return submit(task.user(), validate(task));
    }
}
