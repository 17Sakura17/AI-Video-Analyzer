package com.example.server.source;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.QdrantVectorStore;
import com.example.server.service.SourcePlan;
import com.example.server.utils.EmbeddingUtils;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BilibiliPersistenceTest {
    @EnableTransactionManagement
    static class Transactions {}

    @Test
    @EnabledIfEnvironmentVariable(named = "PHASE7_TEST_PASSWORD", matches = ".+")
    void mysqlSnapshotIsIndexedOnlyOnApprovedCommit() {
        boolean isolated = "true".equals(System.getenv("AI_VIDEO_ANALYZER_ISOLATED_IT"));
        var ds = new DriverManagerDataSource(
                isolated ? "jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?useSSL=false&allowPublicKeyRetrieval=true" :
                "jdbc:mysql://127.0.0.1:13377/ai_video_analyzer_phase7?useSSL=false&allowPublicKeyRetrieval=true",
                isolated ? "test" : "phase7", System.getenv("PHASE7_TEST_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        var db = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        var tx = new TransactionTemplate(manager);
        var vectors = mock(QdrantVectorStore.class);
        var embeddings = mock(EmbeddingUtils.class);
        when(vectors.enabled()).thenReturn(true);
        when(vectors.sourcePointIds(anyLong(), anyString())).thenReturn(Set.of());
        when(embeddings.embedBatch(anyList())).thenReturn(List.of(List.of(0.1, 0.2)));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class);
            context.registerBean(DataSourceTransactionManager.class, () -> manager);
            context.registerBean(OnlineSourceStore.class, () -> new OnlineSourceStore(db, context));
            context.registerBean(ApprovedSources.class, () -> new ApprovedSources(db, vectors,
                    new YouTubeScope(""), "", "TITLE,DESCRIPTION,COMMENT"));
            context.registerBean(SourceIndexService.class, () -> new SourceIndexService(
                    context.getBean(ApprovedSources.class), embeddings, vectors, mock(AgentTelemetry.class), db));
            context.refresh();
            var store = context.getBean(OnlineSourceStore.class);
            var approved = context.getBean(ApprovedSources.class);
            long id = tx.execute(s -> {
                db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'bili-test','','COMPLETED')");
                long key = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                store.register(key, "BILIBILI", "BV1TEST00001", "https://www.bilibili.com/video/BV1TEST00001");
                return key;
            });
            try {
                long attempt = System.currentTimeMillis();
                var video = new YouTubeClient.Video("标题", "简介", "作者", 1700000000000L);
                var comments = new YouTubeClient.Comments("PARTIAL", List.of(new YouTubeClient.Comment(
                        "9007199254740995", "评论正文", 0, 1700000001000L)));
                assertTrue(store.begin(id, attempt, true));
                assertTrue(store.saveVideo(id, attempt, video));
                store.finish(id, attempt, "OK", comments);
                var detail = store.read(id, 0, 10);
                assertEquals("BILIBILI", detail.platform());
                assertEquals(video, detail.video());
                assertEquals(comments.items(), detail.comments());
                assertEquals("PARTIAL", detail.commentStatus());
                assertEquals("", approved.version(id, SourcePlan.fallback("简介和评论")));
                verifyNoInteractions(embeddings);

                ReflectionTestUtils.setField(approved, "bilibiliProcessing", true);
                long next = attempt + 31000;
                assertTrue(store.begin(id, next, true));
                assertTrue(store.saveVideo(id, next, video));
                tx.executeWithoutResult(s -> {
                    store.finish(id, next, "OK", comments);
                    s.setRollbackOnly();
                });
                assertEquals("PENDING", store.read(id, 0, 10).status());
                verifyNoInteractions(embeddings);
                tx.executeWithoutResult(s -> {
                    store.finish(id, next, "OK", comments);
                    verifyNoInteractions(embeddings);
                });
                verify(embeddings).embedBatch(List.of("评论正文"));
                verify(vectors, times(3)).upsertSources(contains(":BILIBILI:BV1TEST00001:"), anyList(), anyList());
                assertEquals(2, approved.read(id, SourcePlan.fallback("简介和评论")).items().size());
                db.update("UPDATE online_video_sources SET fetched_at_ms=1 WHERE media_id=?", id);
                store.cleanup();
                assertEquals("EXPIRED", store.read(id, 0, 10).status());
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM online_video_comments WHERE media_id=?", Integer.class, id));
            } finally {
                db.update("DELETE FROM media_files WHERE id=?", id);
            }
        }
    }
}
