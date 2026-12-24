package com.example.server.source;

import com.example.server.entity.MediaFile;
import com.example.server.task.DownloadTraffic;
import com.example.server.service.MediaIngestService;
import com.example.server.service.MediaService;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.YtDlpUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BilibiliMetadataTest {
    private final DownloadTraffic.Meter meter = mock(DownloadTraffic.Meter.class);
    private static final String LINK = "https://www.bilibili.com/video/BV1Fb4111732/?p=2";
    private static final String INFO = """
            {"extractor_key":"BiliBili","id":"BV1Fb4111732_p2","title":"分集","description":"简介","uploader":"作者","timestamp":1700000000,"_old_archive_ids":["bilibili 123_part2"]}
            """;

    @Test void mapsOnlyMatchingVideos() throws Exception {
        var value = BilibiliMetadata.parse(LINK, INFO);
        assertEquals("123", value.aid());
        assertEquals("BV1Fb4111732_p2", value.videoId());
        assertEquals(new YouTubeClient.Video("分集", "简介", "作者", 1700000000000L), value.video());
        assertNull(BilibiliMetadata.parse(LINK, INFO.replace("_p2", "_p3")));
        assertNull(BilibiliMetadata.parse(LINK, INFO.replace("BV1F", "BV1G")));
        assertNull(BilibiliMetadata.parse(LINK, INFO.replace("BiliBili", "Generic")));
        assertNull(BilibiliMetadata.parse(LINK, INFO.replace("123_part2", "123_part1")).aid());
        assertNull(BilibiliMetadata.parse(LINK, INFO + INFO));
        assertEquals(value, BilibiliMetadata.parse("https://m.bilibili.com/video/av123?p=2", INFO));
        assertNull(BilibiliMetadata.parse("https://m.bilibili.com/video/av456?p=2", INFO));
        assertTrue(BilibiliMetadata.supports("https://b23.tv/aB123"));
        assertFalse(BilibiliMetadata.supports("https://b23.tv.invalid/aB123"));
        assertFalse(BilibiliMetadata.supports("https://name@b23.tv/aB123"));
        assertFalse(BilibiliMetadata.supports(LINK + "&p=1"));
    }

    @Test void importAndRefreshNeverCallYouTube(@TempDir Path dir) throws Exception {
        var downloader = mock(YtDlpUtils.class);
        var store = mock(OnlineSourceStore.class);
        var media = mock(MediaService.class);
        var minio = mock(MinioUtils.class);
        var youtube = mock(YouTubeClient.class);
        var bili = mock(BilibiliClient.class);
        var redis = mock(RedissonClient.class);
        var sources = new OnlineSourceService(store, youtube, Runnable::run, media, null, null, redis, bili, downloader, mock(com.example.server.task.RequestQuota.class));
        var ingest = new MediaIngestService(minio, downloader, media, sources, new YouTubeScope(""), false, "");
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestUrl(LINK, 2L, meter, "fixture"));
        verifyNoInteractions(downloader);
        ReflectionTestUtils.setField(ingest, "bilibiliApproved", true);
        ReflectionTestUtils.setField(sources, "bilibiliApproved", true);
        var saved = new MediaFile();
        saved.setId(7L);
        saved.setUserId(2L);
        var info = BilibiliMetadata.parse(LINK, INFO);
        var file = Files.createFile(dir.resolve("clip.mp4")).toFile();
        when(downloader.downloadBilibili(LINK, meter)).thenReturn(new YtDlpUtils.Download(file, info));
        when(media.calculateMd5(file)).thenReturn("hash");
        when(minio.uploadLocalFile(file)).thenReturn("stored");
        when(media.saveUploadedMedia("WEB_clip.mp4", "stored", 2L, "hash", "url-fixture")).thenReturn(saved);
        when(store.begin(eq(7L), anyLong(), eq(true))).thenReturn(true);
        when(store.saveVideo(eq(7L), anyLong(), eq(info.video()))).thenReturn(true);
        when(bili.comments("123")).thenThrow(new IllegalStateException())
                .thenReturn(new YouTubeClient.Comments("EMPTY", List.of()));
        assertSame(saved, ingest.ingestUrl(LINK, 2L, meter, "fixture"));
        assertEquals("BILIBILI", saved.getSourcePlatform());
        verify(store).register(7, "BILIBILI", info.videoId(), LINK);
        verify(store).finish(eq(7L), anyLong(), eq("OK"), eq(new YouTubeClient.Comments("FAILED", List.of())));
        assertFalse(file.exists());

        when(store.read(7, 0, 1)).thenReturn(new OnlineSourceStore.Detail(7, "BILIBILI", info.videoId(),
                LINK, "OK", "FAILED", 1L, info.video(), List.of(), false, "COMPLETED"));
        when(downloader.refreshBilibili(info.videoId())).thenReturn(info);
        sources.refresh(7L, 2L);
        verify(store).finish(eq(7L), anyLong(), eq("OK"), eq(new YouTubeClient.Comments("EMPTY", List.of())));
        verifyNoInteractions(youtube);
    }
}
