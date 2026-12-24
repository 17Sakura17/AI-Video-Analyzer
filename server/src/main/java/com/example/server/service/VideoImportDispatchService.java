package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.source.*;
import com.example.server.task.*;
import com.example.server.utils.AnalysisTaskKeys;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.NoSuchElementException;

@Service
public class VideoImportDispatchService implements TaskRunner.Handler {
    public enum Type { AVAILABLE, ORIGINAL, REFERENCE }
    public record Request(YouTubeLink link, Type type, boolean collect) {}
    public record Receipt(String importTaskId, Long mediaId, MediaSummary media, TaskEvent event) {}

    private final MediaIngestService ingest;
    private final OnlineSourceService sources;
    private final TaskStore store;
    private final TaskQueue queue;
    private final RequestQuota quota;
    private final TaskEventService events;

    public VideoImportDispatchService(MediaIngestService ingest, OnlineSourceService sources,
                                      TaskStore store, TaskQueue queue, RequestQuota quota, TaskEventService events) {
        this.ingest = ingest;
        this.sources = sources;
        this.store = store;
        this.queue = queue;
        this.quota = quota;
        this.events = events;
    }

    private boolean satisfies(MediaFile file, Type type) {
        if (file == null) return false;
        return "REFERENCE".equals(file.getStatus()) ? type == Type.REFERENCE : ingest.playable(file);
    }

    public Receipt submit(long user, YouTubeLink link, Type requested) {
        Type type = requested == Type.AVAILABLE
                ? (ingest.mayObtain(user, link) ? Type.ORIGINAL : Type.REFERENCE) : requested;
        String key = AnalysisTaskKeys.goalDigest("import:v1:" + user + ":YOUTUBE:" + link.videoId() + ":" + type);
        VideoTask prior = store.live(key);
        if (prior != null && !prior.terminal()) return status(user, prior.id());
        MediaFile existing = sources.existing(link, user);
        boolean collect = sources.needsCollection(link, user);
        if (satisfies(existing, type) && !collect)
            return new Receipt(null, existing.getId(), MediaSummary.from(existing),
                    TaskEvent.of(TaskStatus.of(TaskStatus.State.COMPLETED,"已在媒体库中"),TaskStage.COMPLETED_REUSED));
        if (prior != null) store.invalidate(prior);
        boolean allowed = type == Type.REFERENCE || ingest.mayObtain(user, link) || ingest.playable(existing);
        var request = new Request(link, type, collect && allowed);
        var candidate = store.create(VideoTask.Kind.IMPORT, user, key, request);
        var accepted = queue.submit(candidate, null, null, () -> {
            if (request.collect()) quota.collect("youtube", user, link.videoId());
        });
        return status(user, accepted.id());
    }

    public Receipt status(long user, String id) {
        var task = store.owned(user, id, VideoTask.Kind.IMPORT);
        if (task.result() == null) return new Receipt(id, null, null, task.event());
        Request input = store.decode(task.request(), Request.class);
        MediaFile file = sources.imported(input.link(), user, store.decode(task.result(), Long.class));
        if (!satisfies(file, input.type()))
            throw new NoSuchElementException("导入媒体已失效");
        return new Receipt(id, file.getId(), MediaSummary.from(file), task.event());
    }

    public SseEmitter subscribe(long user, String id) {
        store.owned(user, id, VideoTask.Kind.IMPORT);
        return events.subscribeTask(id, () -> status(user, id).event());
    }

    @Override public String lockKey(VideoTask task) {
        var input = store.decode(task.request(), Request.class);
        return "media:ingest:youtube:" + task.user() + ":" + input.link().videoId();
    }

    @Override public boolean reusable(VideoTask task) {
        try { return status(task.user(), task.id()).mediaId() != null; }
        catch (NoSuchElementException | SecurityException missing) { return false; }
    }

    @Override public VideoTask.Outcome execute(VideoTask task) throws Exception {
        Request request = store.decode(task.request(), Request.class);
        long user = task.user();
        YouTubeLink link = request.link();
        MediaFile file = sources.existing(link, user);
        boolean needOriginal = request.type() == Type.ORIGINAL && !ingest.playable(file);
        if (needOriginal && !ingest.mayObtain(user, link)) throw new TaskRunner.Rejected("未获原片下载授权");
        if (file == null || ("COMPLETED".equals(file.getStatus()) && !ingest.playable(file)))
            file = sources.reference(link, user);
        queue.progress(task, TaskStage.CONSUMING, needOriginal ? "正在导入原片及获准的资料" : "正在整理视频资料");
        // Start collection first. Always drain the future, including when the download fails.
        var future = sources.collectImport(file.getId(), link.videoId(), request.collect(), task.id());
        String metadata;
        try {
            if (needOriginal) file = ingest.obtainOriginal(user, link, file);
        } catch (Exception error) {
            try { future.join(); } catch (RuntimeException collection) { error.addSuppressed(collection); }
            throw error;
        }
        metadata = future.join();
        if ("UNAVAILABLE".equals(metadata)) throw new TaskRunner.Rejected("视频不存在或不可访问");
        if (!satisfies(file, request.type())) throw new IllegalStateException("原片校验失败");
        boolean partial = !"OK".equals(metadata) && !"SKIPPED".equals(metadata);
        if (partial && "REFERENCE".equals(file.getStatus()) && !"PARTIAL".equals(metadata)) {
            if ("DENIED".equals(metadata)) throw new TaskRunner.Rejected("资料采集未获授权");
            throw new IllegalStateException("资料采集未完成");
        }
        String message = partial ? "视频已保存，部分资料暂不可用"
                : "REFERENCE".equals(file.getStatus()) ? "已保存资料引用，未导入原片" : "导入完成";
        return new VideoTask.Outcome(file.getId(), partial, message);
    }
}
