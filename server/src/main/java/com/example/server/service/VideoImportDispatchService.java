package com.example.server.service;

import com.example.server.dto.*;
import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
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
    public record Request(YouTubeLink link, Type type, boolean collect, Boolean download, String url) {
        // Pre-V10 import envelopes have no download field. Their flags were backfilled by Flyway.
        public boolean remote() { return download != null ? download : type == Type.ORIGINAL; }
    }
    public record Receipt(String importTaskId, Long mediaId, MediaSummary media, TaskEvent event, boolean cancellable) {}

    private final MediaIngestService ingest;
    private final OnlineSourceService sources;
    private final TaskStore store;
    private final TaskQueue queue;
    private final DownloadAdmission admission;
    private final DownloadTraffic traffic;
    private final TaskEventService events;
    private final DownloadWorkspace workspace;

    public VideoImportDispatchService(MediaIngestService ingest, OnlineSourceService sources,
                                      TaskStore store, TaskQueue queue, DownloadAdmission admission,
                                      DownloadTraffic traffic, TaskEventService events, DownloadWorkspace workspace) {
        this.ingest = ingest;
        this.sources = sources;
        this.store = store;
        this.queue = queue;
        this.admission = admission;
        this.traffic = traffic;
        this.events = events;
        this.workspace = workspace;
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
                    TaskEvent.of(TaskStatus.of(TaskStatus.State.COMPLETED,"已在媒体库中"),TaskStage.COMPLETED_REUSED), false);
        if (prior != null) store.invalidate(prior);
        boolean allowed = type == Type.REFERENCE || ingest.mayObtain(user, link) || ingest.playable(existing);
        boolean remote = type == Type.ORIGINAL && allowed && !ingest.mapped(user, link) && !ingest.playable(existing);
        return enqueue(user, key, new Request(link, type, collect && allowed, remote, null));
    }

    // Legacy Bilibili and generic links must not bypass the same queue, limit or waiting policy.
    public Receipt submitUrl(long user, String input) {
        String url = ingest.validateUrl(input);
        String key = AnalysisTaskKeys.goalDigest("import:v1:" + user + ":URL:" + url);
        VideoTask prior = store.live(key);
        if (prior != null) {
            if (!prior.terminal() || reusable(prior)) return status(user, prior.id());
            store.invalidate(prior);
        }
        return enqueue(user, key, new Request(null, Type.ORIGINAL, false, true, url));
    }

    private Receipt enqueue(long user, String key, Request request) {
        var candidate = store.create(VideoTask.Kind.IMPORT, user, key, request);
        var accepted = queue.submitImport(candidate, () -> admission.insert(candidate, request.remote(),
                request.collect() ? request.link().videoId() : null));
        return status(user, accepted.id());
    }

    public void cancel(long user, String id) {
        var task = store.owned(user, id, VideoTask.Kind.IMPORT);
        if (task.terminal()) return;
        if (!store.cancelDownload(user, id))
            throw new BusinessException(ErrorCode.CONFLICT, "下载已结束或正在保存，无法取消");
        workspace.cleanup(task.id());
        queue.completed(store.get(id));
    }

    public Receipt status(long user, String id) {
        var task = store.owned(user, id, VideoTask.Kind.IMPORT);
        Request input = store.decode(task.request(), Request.class);
        if (task.result() == null) return new Receipt(id, null, null, task.event(),
                input.remote() && !task.terminal() && task.event().stage() != TaskStage.DOWNLOAD_SAVING);
        long mediaId = store.decode(task.result(), Long.class);
        MediaFile file = input.url() == null ? sources.imported(input.link(), user, mediaId)
                : ingest.imported(mediaId, user);
        if (!satisfies(file, input.type()))
            throw new NoSuchElementException("导入媒体已失效");
        return new Receipt(id, file.getId(), MediaSummary.from(file), task.event(), false);
    }

    public SseEmitter subscribe(long user, String id) {
        store.owned(user, id, VideoTask.Kind.IMPORT);
        return events.subscribeTask(id, () -> status(user, id).event());
    }

    @Override public String lockKey(VideoTask task) {
        var input = store.decode(task.request(), Request.class);
        if (input.url() != null) return "media:ingest:url:" + task.key();
        return "media:ingest:youtube:" + task.user() + ":" + input.link().videoId();
    }

    @Override public int deferSeconds() { return admission.deferSeconds(); }

    @Override public TaskRunner.Permit tryPermit(VideoTask task) {
        var request = store.decode(task.request(), Request.class);
        if (!request.remote()) return TaskRunner.Permit.FREE;
        var slot = admission.tryPermit(task);
        if (slot == null) return null;
        TaskRunner.Permit lease = null;
        try {
            lease = workspace.tryAcquire(task);
            if (lease == null) return null;
            var acquired = lease;
            return () -> {
                try { acquired.close(); } finally { slot.close(); }
            };
        } finally {
            if (lease == null) slot.close();
        }
    }

    @Override public void failed(VideoTask task, Throwable error) {
        // An attempt exhausted by a previous JVM can be finalized without entering tryPermit.
        workspace.cleanup(task.id());
    }

    @Override public boolean reusable(VideoTask task) {
        try { return status(task.user(), task.id()).mediaId() != null; }
        catch (NoSuchElementException | SecurityException missing) { return false; }
    }

    @Override public VideoTask.Outcome execute(VideoTask task) throws Exception {
        Request request = store.decode(task.request(), Request.class);
        long user = task.user();
        if (request.url() != null) {
            if (task.attempts() > 1) {
                MediaFile saved = ingest.savedImport(user, task.id());
                if (saved != null) {
                    if (!ingest.playable(saved)) throw new TaskRunner.Rejected("已保存的原片不可用，请重新导入");
                    return new VideoTask.Outcome(saved.getId(), false, "已恢复原片");
                }
            }
            queue.progress(task, TaskStage.CONSUMING, "正在导入原片");
            try (var meter = traffic.open(task)) {
                var media = ingest.ingestUrl(request.url(), user, meter, task.id());
                return new VideoTask.Outcome(media.getId(), false, "导入完成");
            }
        }
        YouTubeLink link = request.link();
        MediaFile file = sources.existing(link, user);
        boolean needOriginal = request.type() == Type.ORIGINAL && !ingest.playable(file);
        if (needOriginal && !ingest.mayObtain(user, link)) throw new TaskRunner.Rejected("未获原片下载授权");
        boolean remote = needOriginal && !ingest.mapped(user, link);
        if (remote && !request.remote()) throw new TaskRunner.Rejected("原片状态已变更，请重新提交下载");
        if (!remote && request.remote()) admission.reused(task);
        if (file == null || ("COMPLETED".equals(file.getStatus()) && !ingest.playable(file)))
            file = sources.reference(link, user);
        queue.progress(task, TaskStage.CONSUMING, needOriginal ? "正在导入原片及获准的资料" : "正在整理视频资料");
        // Start collection first. Always drain the future, including when the download fails.
        var future = sources.collectImport(file.getId(), link.videoId(), request.collect(), task.id());
        String metadata;
        try (var meter = remote ? traffic.open(task) : null) {
            if (needOriginal) file = ingest.obtainOriginal(user, link, file, meter);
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
