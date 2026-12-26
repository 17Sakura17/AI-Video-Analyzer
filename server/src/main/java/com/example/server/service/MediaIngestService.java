package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.source.BilibiliMetadata;
import com.example.server.source.OnlineSourceService;
import com.example.server.source.YouTubeLink;
import com.example.server.source.YouTubeScope;
import org.springframework.beans.factory.annotation.Value;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.YtDlpUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import com.example.server.task.TaskRunner;
import com.example.server.task.DownloadTraffic.Meter;

@Service
public class MediaIngestService {

    private static final Logger log = LoggerFactory.getLogger(MediaIngestService.class);

    private final MinioUtils minioUtils;
    private final YtDlpUtils ytDlpUtils;
    private final MediaService mediaService;
    private final OnlineSourceService sources;
    @Value("${bilibili.ingest-approved:false}")
    private boolean bilibiliApproved;
    private final boolean youtubeDownloadApproved;
    private final YouTubeScope scope;
    private record VideoKey(long owner, String videoId) {}
    private final Map<VideoKey, Long> originals = new HashMap<>();

    public MediaIngestService(MinioUtils minioUtils,
                              YtDlpUtils ytDlpUtils,
                              MediaService mediaService, OnlineSourceService sources, YouTubeScope scope,
                              @Value("${youtube.download-approved:false}") boolean youtubeDownloadApproved,
                              @Value("${youtube.original-media:}") String originalMedia) {
        this.minioUtils = minioUtils;
        this.ytDlpUtils = ytDlpUtils;
        this.mediaService = mediaService;
        this.sources = sources;
        this.scope = scope;
        this.youtubeDownloadApproved = youtubeDownloadApproved;
        if (!originalMedia.isBlank()) {
            for (String entry : originalMedia.split(",", -1)) {
                String[] parts = entry.trim().split(":", -1);
                if (parts.length != 3 || !parts[1].matches("[a-zA-Z0-9_-]{11}"))
                    throw new IllegalArgumentException("原片映射格式应为 用户ID:YouTube视频ID:原片mediaId");
                var key = new VideoKey(Long.parseLong(parts[0]), parts[1]);
                long original = Long.parseLong(parts[2]);
                if (key.owner() <= 0 || original <= 0 || originals.putIfAbsent(key, original) != null)
                    throw new IllegalArgumentException("原片映射无效或重复");
            }
        }
    }

    public MediaFile ingestFile(MultipartFile file, Long userId) throws Exception {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("上传文件不能为空");

        String filename = mediaService.normalizeVideoFilename(file.getOriginalFilename());
        String md5 = mediaService.calculateMd5(file);
        String fileUrl = minioUtils.uploadFile(file);
        return mediaService.saveUploadedMedia(filename, fileUrl, userId, md5);
    }

    public String validateUrl(String url) {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("视频链接不能为空");
        url = url.trim();
        if (BilibiliMetadata.isPlatform(url)) {
            if (!bilibiliApproved) throw new IllegalArgumentException("服务端尚未批准 B 站视频及资料采集");
            if (!BilibiliMetadata.supports(url)) throw new IllegalArgumentException("请提供 B 站单视频链接");
        }
        if (YouTubeLink.parse(url) != null) throw new IllegalArgumentException("YouTube 请使用异步导入");
        var parsed = okhttp3.HttpUrl.parse(url);
        if (url.length() > 4096 || parsed == null || !parsed.username().isEmpty() || !parsed.password().isEmpty())
            throw new IllegalArgumentException("请提供有效的公开视频链接");
        return parsed.newBuilder().fragment(null).build().toString();
    }

    // Separate namespace from chunk upload UUIDs. Survives a crash between media insert and task completion.
    private String importReceipt(String taskId) {
        return "url-" + taskId.replace("-", "");
    }

    public MediaFile savedImport(long user, String taskId) {
        return mediaService.findCompletedUpload(user, importReceipt(taskId));
    }

    public MediaFile ingestUrl(String url, Long userId, Meter meter, String taskId) throws Exception {
        return download(validateUrl(url), userId, null, null, meter, importReceipt(taskId));
    }

    MediaFile imported(long id, long user) {
        return mediaService.requireOwnedMedia(id, user);
    }

    public boolean mapped(long user, YouTubeLink link) {
        return originals.containsKey(new VideoKey(user, link.videoId()));
    }

    public boolean playable(MediaFile file) {
        return file != null && "COMPLETED".equals(file.getStatus()) && file.getContentHash() != null
                && !file.getContentHash().isBlank() && minioUtils.available(file.getFilePath());
    }

    public boolean mayObtain(long user, YouTubeLink link) {
        return mapped(user, link)
                || scope.mayDownload(youtubeDownloadApproved, user, link.videoId(), System.currentTimeMillis());
    }

    public MediaFile obtainOriginal(long userId, YouTubeLink link, MediaFile target, Meter meter) throws Exception {
        if (playable(target)) return target;
        Long originalId = originals.get(new VideoKey(userId, link.videoId()));
        if (originalId != null) {
            MediaFile original = mediaService.requireOwnedMedia(originalId, userId);
            if (!playable(original)) throw new TaskRunner.Rejected("关联原片尚不可用");
            String name = mediaService.normalizeVideoFilename(original.getFilename());
            return complete(target, link, name, minioUtils.copyVideo(original.getFilePath()), original.getContentHash());
        }
        if (!scope.mayDownload(youtubeDownloadApproved, userId, link.videoId(), System.currentTimeMillis()))
            throw new TaskRunner.Rejected("未获原片下载授权");
        return download("https://www.youtube.com/watch?v=" + link.videoId(), userId, link, target, meter, null);
    }

    private MediaFile complete(MediaFile target, YouTubeLink link, String name, String path, String hash) {
        try {
            return sources.completeReference(target, link, name, path, hash);
        } catch (RuntimeException e) {
            try { minioUtils.removeFile(path); }
            catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    private MediaFile download(String url, Long userId, YouTubeLink link, MediaFile existing, Meter meter, String receipt) throws Exception {
        if (meter == null) throw new TaskRunner.Rejected("原片状态已变更，请重新提交下载");
        BilibiliMetadata metadata = null;
        File tempFile;
        String md5;
        String name;
        String fileUrl;
        if (existing != null) sources.recordDownload(existing.getId(), "DOWNLOADING");
        try {
            // Bind the download to the same canonical ID used by videos.list and commentThreads.list.
            if (BilibiliMetadata.supports(url)) {
                var download = ytDlpUtils.downloadBilibili(url, meter);
                tempFile = download.file();
                metadata = download.metadata();
            } else {
                tempFile = ytDlpUtils.downloadVideo(url, meter);
            }
            md5 = mediaService.calculateMd5(tempFile);
            name = "WEB_" + tempFile.getName();
            if (existing != null) name = mediaService.normalizeVideoFilename(name);
            fileUrl = minioUtils.uploadLocalFile(tempFile);
        } catch (Exception failure) {
            if (existing == null) throw failure;
            sources.recordDownload(existing.getId(), "FAILED");
            if (failure instanceof InterruptedException) throw failure;
            log.warn("youtube_download_failed mediaId={} type={} http403={}", existing.getId(),
                    failure.getClass().getSimpleName(), String.valueOf(failure.getMessage()).contains("HTTP Error 403"));
            throw failure;
        }
        if (existing != null) {
            try {
                var saved = complete(existing, link, name, fileUrl, md5);
                removeSaved(tempFile);
                return saved;
            } catch (RuntimeException failure) {
                sources.recordDownload(existing.getId(), "FAILED");
                throw failure;
            }
        }
        MediaFile file = mediaService.saveUploadedMedia(name, fileUrl, userId, md5, receipt);
        removeSaved(tempFile);
        if (metadata != null) sources.attachBilibili(file, url, metadata);
        return file;
    }

    // A failed upload or SQL commit must leave the validated local copy for redelivery.
    private void removeSaved(File temp) {
        if (!temp.delete() && temp.exists()) log.warn("temporary_video_cleanup_deferred");
    }
}
