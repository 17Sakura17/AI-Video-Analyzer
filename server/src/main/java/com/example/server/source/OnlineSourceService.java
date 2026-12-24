package com.example.server.source;

import com.example.server.common.ErrorCode;
import com.example.server.task.RequestQuota;
import java.util.concurrent.CompletableFuture;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.MediaService;
import com.example.server.source.YouTubeClient.Comments;
import com.example.server.utils.YtDlpUtils;

import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.LongConsumer;

@Service
public class OnlineSourceService {
    private static final Logger log = LoggerFactory.getLogger(OnlineSourceService.class);
    private final OnlineSourceStore store;
    private final RequestQuota quota;
    private final YouTubeClient youtube;
    private final Executor executor;
    private final MediaService media;
    private final MediaFileMapper files;
    private final TransactionTemplate transactions;
    private final RedissonClient redis;
    private final BilibiliClient bilibili;
    private final YtDlpUtils downloader;
    @Value("${bilibili.ingest-approved:false}")
    private boolean bilibiliApproved;

    public OnlineSourceService(OnlineSourceStore store, YouTubeClient youtube,
                               @Qualifier("sourceExecutor") Executor executor, MediaService media,
                               MediaFileMapper files, TransactionTemplate transactions, RedissonClient redis,
                               BilibiliClient bilibili, YtDlpUtils downloader, RequestQuota quota) {
        this.quota = quota;
        this.bilibili = bilibili;
        this.downloader = downloader;
        this.store = store;
        this.youtube = youtube;
        this.executor = executor;
        this.media = media;
        this.files = files;
        this.transactions = transactions;
        this.redis = redis;
    }

    public MediaFile reference(YouTubeLink link, Long userId) {
        MediaFile file = new MediaFile();
        file.setUserId(userId);
        file.setFilename("YouTube · " + link.videoId());
        file.setStatus("REFERENCE");
        file.setSourcePlatform("YOUTUBE");
        file.setFilePath("");
        file.setUploadTime(LocalDateTime.now());
        transactions.executeWithoutResult(tx -> {
            files.insert(file);
            store.register(file.getId(), link);
        });
        media.invalidateUserList(userId);
        return file;
    }

    public boolean needsCollection(YouTubeLink link, long user) {
        var row = store.findYouTube(user, link.videoId());
        return youtube.configured() && (row == null || row.fetchedAtMs() == null || row.needsRefresh(System.currentTimeMillis()));
    }

    public CompletableFuture<String> collectImport(long id, String videoId, boolean requested, String taskId) {
        if (!requested) return CompletableFuture.completedFuture("SKIPPED");
        return CompletableFuture.supplyAsync(() -> {
            long attempt = System.currentTimeMillis();
            if (!store.beginImport(id, attempt, youtube.configured(), taskId)) {
                var detail = store.read(id, 0, 1);
                return detail.status();
            }
            if (!youtube.configured()) return "NO_KEY";
            return collect(id, attempt, videoId);
        }, executor);
    }

    public MediaFile existing(YouTubeLink link, long userId) {
        var row = store.findYouTube(userId, link.videoId());
        if (row == null) return null;
        MediaFile file = media.requireOwnedEntry(row.id(), userId);
        file.setSourcePlatform("YOUTUBE");
        return file;
    }

    public MediaFile imported(YouTubeLink link, long user, long mediaId) {
        var file = media.requireOwnedEntry(mediaId, user);
        var detail = store.read(mediaId, 0, 1);
        if (!"YOUTUBE".equals(detail.platform()) || !link.videoId().equals(detail.platformVideoId()))
            throw new java.util.NoSuchElementException("在线来源已变更");
        file.setSourcePlatform("YOUTUBE");
        return file;
    }

    public MediaFile completeReference(MediaFile file, YouTubeLink link, String name, String path, String hash) {
        if (!store.completeReference(file.getId(), file.getUserId(), link.videoId(), name, path, hash))
            throw new IllegalStateException("视频资料已变更，请刷新重试");
        file.setFilename(name);
        file.setFilePath(path);
        file.setContentHash(hash);
        file.setStatus("COMPLETED");
        media.rememberContentHash(file.getId(), hash);
        media.invalidateUserList(file.getUserId());
        return file;
    }

    public void attachBilibili(MediaFile file, String url, BilibiliMetadata metadata) {
        if (!bilibiliApproved) return;
        long id = file.getId();
        try {
            store.register(id, "BILIBILI", metadata.videoId(), url);
            file.setSourcePlatform("BILIBILI");
            media.invalidateUserList(file.getUserId());
            submitBilibili(id, file.getUserId(), metadata.videoId(), metadata);
        } catch (RuntimeException e) {
            log.warn("bilibili_registration_failed mediaId={} type={}", id, e.getClass().getSimpleName());
        }
    }

    private void submitBilibili(long id, long userId, String videoId, BilibiliMetadata initial) {
        submit(id, userId, "bilibili", videoId, true, initial, attempt -> {
            boolean saved = initial != null;
            try {
                BilibiliMetadata metadata = saved ? initial : downloader.refreshBilibili(videoId);
                if (metadata == null || !videoId.equals(metadata.videoId()))
                    throw new IllegalStateException("视频标识不匹配");
                if (!saved && !store.saveVideo(id, attempt, metadata.video())) return;
                saved = true;
                store.finish(id, attempt, "OK", bilibili.comments(metadata.aid()));
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("bilibili_collection_failed mediaId={} type={}", id, e.getClass().getSimpleName());
                store.finish(id, attempt, saved ? "OK" : "FAILED", new Comments(saved ? "FAILED" : "SKIPPED", List.of()));
            }
        });
    }

    // 临时进度不参与权限判断。可播放状态始终以 media_files 为准。
    public void recordDownload(long id, String status) {
        try {
            redis.<String>getBucket("media:youtube:download:" + id).set(status,
                    "DOWNLOADING".equals(status) ? Duration.ofMinutes(35) : Duration.ofDays(1));
        } catch (RuntimeException e) {
            log.warn("download_status_write_failed mediaId={}", id);
        }
    }

    private String downloadStatus(MediaFile file) {
        if ("COMPLETED".equals(file.getStatus())) return "COMPLETED";
        try {
            String state = redis.<String>getBucket("media:youtube:download:" + file.getId()).get();
            return state == null ? "REFERENCE" : state;
        } catch (RuntimeException e) {
            return "REFERENCE";
        }
    }

    public OnlineSourceStore.Detail read(Long id, Long userId, int offset, int limit) {
        MediaFile file = media.requireOwnedEntry(id, userId);
        if (offset < 0 || offset > 1000 || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("分页范围无效");
        }
        return store.read(id, offset, limit).withDownloadStatus(downloadStatus(file));
    }

    public void refresh(Long id, Long userId) {
        media.requireOwnedEntry(id, userId);
        var detail = store.read(id, 0, 1);
        if ("BILIBILI".equals(detail.platform())) {
            if (!bilibiliApproved) throw new IllegalArgumentException("服务端尚未批准 B 站视频及资料采集");
            submitBilibili(id, userId, detail.platformVideoId(), null);
            return;
        }
        if (!"YOUTUBE".equals(detail.platform())) throw new IllegalArgumentException("不支持刷新该来源");
        if (!youtube.configured()) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "服务端未配置 YouTube API Key");
        submit(id, userId, detail.platformVideoId());
    }

    private void submit(long id, long userId, String videoId) {
        submit(id, userId, "youtube", videoId, youtube.configured(), null, attempt -> collect(id, attempt, videoId));
    }

    private void submit(long id, long userId, String platform, String videoId, boolean enabled,
                        BilibiliMetadata initial, LongConsumer task) {
        if (enabled) quota.collect(platform, userId, videoId);
        long attempt = System.currentTimeMillis();
        if (!store.begin(id, attempt, enabled)) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "正在采集或刚刚刷新，请至少间隔 30 秒");
        }
        if (!enabled) return;
        boolean saved = false;
        try {
            if (initial != null) {
                if (!store.saveVideo(id, attempt, initial.video())) return;
                saved = true;
            }
            executor.execute(() -> task.accept(attempt));
        } catch (RuntimeException e) {
            store.finish(id, attempt, saved ? "OK" : "FAILED", new Comments(saved ? "FAILED" : "SKIPPED", List.of()));
        }
    }

    String collect(long id, long attempt, String videoId) {
        boolean saved = false;
        try {
            saved = store.saveVideo(id, attempt, youtube.video(videoId));
            if (!saved) return "STALE";
            var comments = youtube.comments(videoId);
            store.finish(id, attempt, "OK", comments);
            return comments.status().equals("FAILED") ? "PARTIAL" : "OK";
        } catch (RuntimeException e) {
            String reason = e instanceof YouTubeClient.Failure ? e.getMessage() : "FAILED";
            log.warn("source_collection_failed mediaId={} reason={}", id, reason);
            store.finish(id, attempt, saved ? "OK" : reason, new Comments(saved ? reason : "SKIPPED", List.of()));
            return saved ? "PARTIAL" : reason;
        }
    }
}
