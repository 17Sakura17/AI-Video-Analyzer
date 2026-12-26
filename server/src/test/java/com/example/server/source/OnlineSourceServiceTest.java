package com.example.server.source;

import com.example.server.entity.MediaFile;
import com.example.server.task.DownloadTraffic;
import com.example.server.service.VideoImportDispatchService;
import com.example.server.task.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.service.MediaIngestService;
import com.example.server.service.MediaService;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.YtDlpUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.redisson.api.RBucket;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionStatus;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlineSourceServiceTest {
    private final DownloadTraffic.Meter meter = mock(DownloadTraffic.Meter.class);
    private final OnlineSourceStore store = mock(OnlineSourceStore.class);
    private final MediaService media = mock(MediaService.class);
    private final YouTubeClient youtube = mock(YouTubeClient.class);
    private final RedissonClient redis = mock(RedissonClient.class);
    private final OnlineSourceService service = new OnlineSourceService(store, youtube, Runnable::run,
            media, null, null, redis, null, null, mock(RequestQuota.class));
    private final YouTubeLink link = YouTubeLink.parse("https://youtu.be/Abcd0123_-Z");

    private TransactionTemplate immediateTransaction() {
        var transactions = mock(TransactionTemplate.class);
        doAnswer(call -> {
            call.<Consumer<TransactionStatus>>getArgument(0).accept(mock(TransactionStatus.class));
            return null;
        }).when(transactions).executeWithoutResult(any());
        return transactions;
    }

    @Test
    void firstImportRunsBothBranchesConcurrentlyAndKeepsVideoIfApiFails(@TempDir Path dir) throws Exception {
        var files = mock(MediaFileMapper.class);
        var savedFile = new java.util.concurrent.atomic.AtomicReference<MediaFile>();
        when(files.insert(any(MediaFile.class))).thenAnswer(call -> {
            savedFile.set(call.getArgument(0));
            call.<MediaFile>getArgument(0).setId(7L);
            return 1;
        });
        var lock = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        RBucket<String> progress = mock(RBucket.class);
        when(redis.<String>getBucket("media:youtube:download:7")).thenReturn(progress);
        when(youtube.configured()).thenReturn(true);
        when(store.beginImport(eq(7L), anyLong(), eq(true), anyString())).thenReturn(true);
        var collecting = new CountDownLatch(1);
        var downloading = new CountDownLatch(1);
        when(youtube.video(link.videoId())).thenAnswer(call -> {
            collecting.countDown();
            if (!downloading.await(5, TimeUnit.SECONDS)) throw new AssertionError("下载未并行启动");
            throw new IllegalStateException("API unavailable");
        });
        var downloader = mock(YtDlpUtils.class);
        var file = Files.createFile(dir.resolve("clip.mp4")).toFile();
        when(downloader.downloadVideo("https://www.youtube.com/watch?v=" + link.videoId(), meter)).thenAnswer(call -> {
            verify(store).register(7L, link);
            downloading.countDown();
            assertTrue(collecting.await(5, TimeUnit.SECONDS));
            return file;
        });
        var minio = mock(MinioUtils.class);
        when(media.calculateMd5(file)).thenReturn("hash");
        when(media.normalizeVideoFilename("WEB_clip.mp4")).thenReturn("WEB_clip.mp4");
        when(minio.uploadLocalFile(file)).thenReturn("stored");
        when(store.completeReference(7, 2, link.videoId(), "WEB_clip.mp4", "stored", "hash")).thenReturn(true);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var sources = new OnlineSourceService(store, youtube, executor, media, files, immediateTransaction(), redis, null, null, mock(RequestQuota.class));
            var ingest = new MediaIngestService(minio, downloader, media, sources, new YouTubeScope(""), true, "");
            when(minio.available("stored")).thenReturn(true);
            var tasks = new TaskStore(null, new ObjectMapper());
            var traffic = mock(DownloadTraffic.class);
            when(traffic.open(any())).thenReturn(meter);
            var worker = new VideoImportDispatchService(ingest, sources, tasks, mock(TaskQueue.class), null, traffic, null, null);
            var task = tasks.create(VideoTask.Kind.IMPORT, 2, "key",
                    new VideoImportDispatchService.Request(link, VideoImportDispatchService.Type.ORIGINAL, true, true, null));
            var outcome = worker.execute(task);
            assertEquals(7L, outcome.value());
            assertTrue(outcome.partial());
            var result = com.example.server.dto.MediaSummary.from(savedFile.get());
            assertEquals(7L, result.id());
            assertEquals("COMPLETED", result.status());
            assertEquals("YOUTUBE", result.sourcePlatform());
        }
        verify(store).finish(eq(7L), anyLong(), eq("FAILED"), any());
        verify(progress).set(eq("DOWNLOADING"), any(Duration.class));
        verify(media, never()).saveUploadedMedia(any(), any(), any(), any());
        assertFalse(file.exists());
    }

    @Test
    void forbiddenDownloadPreservesCollectedDataAndRetryUsesSameId(@TempDir Path dir) throws Exception {
        var lock = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        var ref = new MediaFile();
        ref.setId(7L);
        ref.setUserId(2L);
        ref.setStatus("REFERENCE");
        when(store.findYouTube(2, link.videoId())).thenReturn(
                new OnlineSourceStore.Existing(7, "OK", System.currentTimeMillis(), 0));
        when(media.requireOwnedEntry(7L, 2L)).thenReturn(ref);
        RBucket<String> progress = mock(RBucket.class);
        when(redis.<String>getBucket("media:youtube:download:7")).thenReturn(progress);
        var downloader = mock(YtDlpUtils.class);
        var minio = mock(MinioUtils.class);
        var file = Files.createFile(dir.resolve("clip.mp4")).toFile();
        when(downloader.downloadVideo(anyString(), eq(meter))).thenThrow(new IllegalStateException("HTTP Error 403")).thenReturn(file);
        var ingest = new MediaIngestService(minio, downloader, media, service, new YouTubeScope(""), true, "");
        assertThrows(IllegalStateException.class, () -> ingest.obtainOriginal(2L, link, ref, meter));
        assertEquals("REFERENCE", ref.getStatus());
        verify(progress).set(eq("FAILED"), any(Duration.class));
        when(progress.get()).thenReturn("FAILED");
        when(store.read(7, 0, 1)).thenReturn(new OnlineSourceStore.Detail(7, "YOUTUBE", link.videoId(),
                link.originalUrl(), "OK", "OK", 123L, null, List.of(), false, null));
        var detail = service.read(7L, 2L, 0, 1);
        assertEquals("FAILED", detail.downloadStatus());
        assertEquals("OK", detail.commentStatus());
        when(media.calculateMd5(file)).thenReturn("hash");
        when(media.normalizeVideoFilename("WEB_clip.mp4")).thenReturn("WEB_clip.mp4");
        when(minio.uploadLocalFile(file)).thenReturn("stored");
        when(minio.available("stored")).thenReturn(true);
        when(store.completeReference(7, 2, link.videoId(), "WEB_clip.mp4", "stored", "hash")).thenReturn(true);
        assertSame(ref, ingest.obtainOriginal(2L, link, ref, meter));
        assertEquals("COMPLETED", service.read(7L, 2L, 0, 1).downloadStatus());
        assertSame(ref, ingest.obtainOriginal(2L, link, ref, meter));
        verify(downloader, times(2)).downloadVideo(anyString(), eq(meter));
        verify(store, never()).begin(anyLong(), anyLong(), anyBoolean());
        verifyNoInteractions(youtube);
    }

    @Test
    void commentFailurePreservesVideo() {
        var video = new YouTubeClient.Video("标题", "简介", "频道", 123);
        when(youtube.video(link.videoId())).thenReturn(video);
        when(store.saveVideo(7, 1, video)).thenReturn(true);
        when(youtube.comments(link.videoId())).thenThrow(new IllegalStateException());
        service.collect(7, 1, link.videoId());
        verify(store).finish(7, 1, "OK", new YouTubeClient.Comments("FAILED", List.of()));
    }

    @Test
    void rejectsOtherUsersBeforeReadingOrRefreshing() {
        when(media.requireOwnedEntry(7L, 2L)).thenThrow(new SecurityException());
        assertThrows(SecurityException.class, () -> service.read(7L, 2L, 0, 20));
        assertThrows(SecurityException.class, () -> service.refresh(7L, 2L));
        verifyNoInteractions(store, youtube);
    }

    @Test
    void referenceNeverDownloadsAndLocalUploadNeverCollects() throws Exception {
        var sources = mock(OnlineSourceService.class);
        var downloader = mock(YtDlpUtils.class);
        var minio = mock(MinioUtils.class);
        var ingest = new MediaIngestService(minio, downloader, media, sources, new YouTubeScope(""), false, "");
        var lock = mock(RLock.class);
        assertFalse(ingest.mayObtain(2L,link));
        assertThrows(TaskRunner.Rejected.class, () -> ingest.obtainOriginal(2L, link, null, meter));
        verifyNoInteractions(downloader, minio);
        var file = new MockMultipartFile("file", "local.mp4", "video/mp4", new byte[]{1});
        when(media.normalizeVideoFilename("local.mp4")).thenReturn("local.mp4");
        when(media.calculateMd5(file)).thenReturn("hash");
        when(minio.uploadFile(file)).thenReturn("local");
        ingest.ingestFile(file, 2L);
        verify(media).saveUploadedMedia("local.mp4", "local", 2L, "hash");
        verifyNoMoreInteractions(sources);
    }

    @Test
    void otherPlatformsStillDownloadWithoutSourceCalls(@TempDir Path dir) throws Exception {
        var downloader = mock(YtDlpUtils.class);
        var minio = mock(MinioUtils.class);
        var file = Files.createFile(dir.resolve("other.mp4")).toFile();
        String url = "https://vimeo.com/1234";
        when(downloader.downloadVideo(url, meter)).thenReturn(file);
        when(media.calculateMd5(file)).thenReturn("hash");
        when(minio.uploadLocalFile(file)).thenReturn("stored");
        new MediaIngestService(minio, downloader, media, service, new YouTubeScope(""), false, "").ingestUrl(url, 2L, meter, "fixture");
        verify(media).saveUploadedMedia("WEB_other.mp4", "stored", 2L, "hash", "url-fixture");
        verifyNoInteractions(store, youtube);
    }

    @Test
    void originalPromotesReferenceAndKeepsItsSnapshot() throws Exception {
        var downloader = mock(YtDlpUtils.class);
        var minio = mock(MinioUtils.class);
        var lock = mock(RLock.class);
        when(redis.getLock("media:ingest:youtube:2:" + link.videoId())).thenReturn(lock);
        when(lock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        var ref = new MediaFile();
        ref.setId(7L);
        ref.setUserId(2L);
        ref.setStatus("REFERENCE");
        var original = new MediaFile();
        original.setFilename("source.mp4");
        original.setStatus("COMPLETED");
        original.setContentHash("hash");
        original.setFilePath("source");
        when(store.findYouTube(2, link.videoId())).thenReturn(
                new OnlineSourceStore.Existing(7, "OK", System.currentTimeMillis(), 0));
        when(media.requireOwnedEntry(7L, 2L)).thenReturn(ref);
        when(media.requireOwnedMedia(3L, 2L)).thenReturn(original);
        when(media.normalizeVideoFilename("source.mp4")).thenReturn("source.mp4");
        when(minio.copyVideo("source")).thenReturn("copy");
        when(minio.available("source")).thenReturn(true);
        when(minio.available("copy")).thenReturn(true);
        when(store.completeReference(7, 2, link.videoId(), "source.mp4", "copy", "hash")).thenReturn(true);
        var ingest = new MediaIngestService(minio, downloader, media, service, new YouTubeScope(""), false,
                "2:" + link.videoId() + ":3");
        assertSame(ref, ingest.obtainOriginal(2L, link, ref, meter));
        assertEquals("COMPLETED", ref.getStatus());
        assertEquals("copy", ref.getFilePath());
        assertSame(ref, ingest.obtainOriginal(2L, link, ref, meter));
        verify(minio, times(1)).copyVideo("source");
        verify(minio, times(1)).available("copy");
        verifyNoInteractions(youtube, downloader);
        verify(media).invalidateUserList(2L);
    }

    @Test
    void foreignOriginalCannotBeBound() throws Exception {
        var minio = mock(MinioUtils.class);
        var lock = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        when(media.requireOwnedMedia(3L, 2L)).thenThrow(new SecurityException());
        var ingest = new MediaIngestService(minio, null, media, service, new YouTubeScope(""), false,
                "2:" + link.videoId() + ":3");
        assertThrows(SecurityException.class, () -> ingest.obtainOriginal(2L, link, null, meter));
        verifyNoInteractions(minio, youtube);
    }

    @Test
    void authorizedDownloadUpgradesOnlyExistingReferenceAndRollsBackLostRace(@TempDir Path dir) throws Exception {
        var minio = mock(MinioUtils.class);
        var lock = mock(RLock.class);
        var downloader = mock(YtDlpUtils.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(10, TimeUnit.SECONDS)).thenReturn(true);
        var ref = new MediaFile();
        ref.setId(7L);
        ref.setUserId(2L);
        ref.setStatus("REFERENCE");
        when(store.findYouTube(2, link.videoId())).thenReturn(
                new OnlineSourceStore.Existing(7, "PENDING", null, System.currentTimeMillis()));
        when(media.requireOwnedEntry(7L, 2L)).thenReturn(ref);
        var file = Files.createFile(dir.resolve("test.mp4")).toFile();
        when(downloader.downloadVideo("https://www.youtube.com/watch?v=" + link.videoId(), meter)).thenReturn(file);
        when(media.calculateMd5(file)).thenReturn("hash");
        when(media.normalizeVideoFilename("WEB_test.mp4")).thenReturn("WEB_test.mp4");
        when(minio.uploadLocalFile(file)).thenReturn("uploaded");
        var ingest = new MediaIngestService(minio, downloader, media, service, new YouTubeScope(""), true, "");
        assertThrows(IllegalStateException.class, () -> ingest.obtainOriginal(2L, link, ref, meter));
        verify(store).completeReference(7, 2, link.videoId(), "WEB_test.mp4", "uploaded", "hash");
        verify(minio).removeFile("uploaded");
        verifyNoInteractions(youtube);
        assertTrue(file.exists(), "keep the local copy until the reference commit succeeds");
    }

    @Test
    void registrationFailureDefersDownloadUntilRetry() throws Exception {
        var files = mock(MediaFileMapper.class);
        when(files.insert(any(MediaFile.class))).thenThrow(new IllegalStateException("registration unavailable"));
        var failing = new OnlineSourceService(store,youtube,Runnable::run,media,files,immediateTransaction(),
                redis,null,null,mock(RequestQuota.class));
        var tasks = new TaskStore(null,new ObjectMapper());
        var ingest = mock(MediaIngestService.class);
        when(ingest.mayObtain(2L,link)).thenReturn(true);
        var worker = new VideoImportDispatchService(ingest,failing,tasks,null,null,null,null,null);
        var task = tasks.create(VideoTask.Kind.IMPORT, 2, "key",
                new VideoImportDispatchService.Request(link,VideoImportDispatchService.Type.ORIGINAL,true,true,null));
        assertThrows(IllegalStateException.class, () -> worker.execute(task));
        verify(ingest,never()).obtainOriginal(anyLong(),any(),any(),any());
        verifyNoInteractions(youtube);
    }
}
