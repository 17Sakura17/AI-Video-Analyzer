package com.example.server.service;

import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MediaServiceTest {
    @Test
    void concurrentMergeReturnsCommittedMediaAndRemovesOnlyTheLosingObject() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        MinioUtils minio = mock(MinioUtils.class);
        MediaService service = new MediaService(mapper, null, minio, null, null, null, null, null);
        String uploadId = UUID.randomUUID().toString();
        MediaFile winner = new MediaFile();
        winner.setId(42L);
        winner.setUserId(7L);
        winner.setFilePath("stored.mp4");
        winner.setUploadId(uploadId);
        when(mapper.insert(any(MediaFile.class))).thenThrow(new DuplicateKeyException("uk_media_user_upload"));
        when(mapper.selectOne(any())).thenReturn(winner);

        assertSame(winner, service.saveUploadedMedia("sample.mp4", "retry.mp4", 7L, "hash", uploadId));

        verify(mapper).insert(argThat((MediaFile row) -> uploadId.equals(row.getUploadId()) && row.getUserId() == 7L));
        verify(minio).removeFile("retry.mp4");
        verifyNoMoreInteractions(minio);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SOURCE_TEST_DB_URL", matches = "jdbc:mysql://(localhost:3307/ai_video_analyzer_v4_test_[0-9]+|127[.]0[.]0[.]1:23306/ai_video_analyzer_it)[?].*")
    void uploadIdIsUniquePerOwnerAndOrdinaryUploadsCanRepeat() {
        var source = new DriverManagerDataSource(System.getenv("SOURCE_TEST_DB_URL"),
                System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(source);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            String insert = "INSERT INTO media_files(user_id,upload_id,filename,file_path,status) VALUES (?,?,'test.mp4','test','COMPLETED')";
            String uploadId = UUID.randomUUID().toString();
            assertEquals(1, db.update(insert, 7L, uploadId));
            assertEquals(1, db.update(insert, 8L, uploadId));
            assertEquals(1, db.update(insert, 7L, null));
            assertEquals(1, db.update(insert, 7L, null));
            assertThrows(DuplicateKeyException.class, () -> db.update(insert, 7L, uploadId));
        });
    }

    @Test
    void deletionAttemptsIndependentCleanupAndInvalidatesListAfterFailures() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("media:list:v3:user:7:generation")).thenReturn("before");
        AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
        AgentTelemetry telemetry = mock(AgentTelemetry.class);
        QdrantVectorStore vectors = mock(QdrantVectorStore.class);
        VideoContextService contexts = mock(VideoContextService.class);
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class),
                new ObjectMapper(), checkpoints, telemetry, vectors, contexts);
        MediaFile media = new MediaFile();
        media.setId(42L);
        media.setUserId(7L);
        when(mapper.selectById(42L)).thenReturn(media);
        when(redis.delete(anyCollection())).thenThrow(new IllegalStateException("Redis unavailable"));
        doThrow(new IllegalStateException("frame cleanup failed")).when(contexts).deleteEvidenceFrames(null);
        doThrow(new IllegalStateException("telemetry unavailable")).when(telemetry).deleteTask(42L);

        assertDoesNotThrow(() -> service.deleteOwnedMedia(42L, 7L));

        verify(mapper).deleteById(42L);
        verify(checkpoints).deleteMedia(42L);
        verify(vectors).deleteMedia(42L);
        verify(redis).delete("media:list:v3:user:7:before");
    }

    @Test
    void aListQueryFinishingAfterDeletionCannotRestoreTheOldCacheForFutureReaders() {
        MediaFileMapper mapper = mock(MediaFileMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Map<String, String> cache = new HashMap<>();
        when(values.get(anyString())).thenAnswer(call -> cache.get(call.getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString()))
                .thenAnswer(call -> cache.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString());
        doAnswer(call -> { cache.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        when(redis.delete(anyString())).thenAnswer(call -> cache.remove(call.getArgument(0)) != null);
        MediaService service = new MediaService(mapper, redis, mock(MinioUtils.class), new ObjectMapper(),
                mock(AgentCheckpointService.class), mock(AgentTelemetry.class),
                mock(QdrantVectorStore.class), mock(VideoContextService.class));
        MediaFile deleted = new MediaFile(); deleted.setId(42L);
        when(mapper.selectList(any())).thenAnswer(call -> {
            service.invalidateUserList(7L);
            return List.of(deleted); // Snapshot was read just before the delete committed.
        }).thenReturn(List.of());

        assertEquals(1, service.listByUser(7L).size());
        assertTrue(service.listByUser(7L).isEmpty());
        assertTrue(service.listByUser(7L).isEmpty());
        verify(mapper, times(2)).selectList(any());
    }
}
