package com.example.server.source;

import com.example.server.dto.*;
import com.example.server.service.*;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.stream.IntStream;

import static com.example.server.dto.SourceType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SourceIndexTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SOURCE_TEST_DB_URL", matches = "jdbc:mysql://(localhost:3307/ai_video_analyzer_v4_test_[0-9]+|127[.]0[.]0[.]1:23306/ai_video_analyzer_it)[?].*")
    void deploymentWideTypesAuthorizeCommentsWithoutSnapshotGrants() {
        var ds = new DriverManagerDataSource(System.getenv("SOURCE_TEST_DB_URL"),
                System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(ds);
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'policy','','REFERENCE')");
            long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            long now = System.currentTimeMillis();
            db.update("""
                    INSERT INTO online_video_sources
                    (media_id,platform,platform_video_id,original_url,status,comment_status,attempted_at_ms,fetched_at_ms)
                    VALUES (?,'YOUTUBE','PolicyTest1','local','OK','OK',?,?)
                    """, id, now, now);
            db.update("INSERT INTO online_video_comments VALUES (?,?,?,?,?)", id, "c1", "真实感评论", 1, now);
            var plan = SourcePlan.fallback("观众如何评价视频");
            assertTrue(new ApprovedSources(db, null, new YouTubeScope(""), "").read(id, plan).items().isEmpty());
            var snapshot = new ApprovedSources(db, null, new YouTubeScope(""), "", "COMMENT").read(id, plan);
            assertEquals(1, snapshot.items().size());
            var item = snapshot.items().getFirst();
            assertEquals(COMMENT, item.sourceType());
            assertEquals("YOUTUBE", item.platform());
            assertEquals("PolicyTest1", item.platformVideoId());
            assertEquals(id + ":YOUTUBE:PolicyTest1:" + now + ":COMMENT", snapshot.version());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SOURCE_TEST_DB_URL", matches = "jdbc:mysql://(localhost:3307/ai_video_analyzer_v4_test_[0-9]+|127[.]0[.]0[.]1:23306/ai_video_analyzer_it)[?].*")
    @EnabledIfEnvironmentVariable(named = "SOURCE_QDRANT_TEST", matches = "true")
    void isolatedMysqlAndQdrantLifecycle() {
        var ds = new DriverManagerDataSource(System.getenv("SOURCE_TEST_DB_URL"),
                System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(ds);
        boolean isolated = ds.getUrl().contains(":23306/ai_video_analyzer_it?");
        var vectors = new QdrantVectorStore(true, isolated ? "http://127.0.0.1:26333" : "http://127.0.0.1:6333",
                isolated ? "" : System.getenv().getOrDefault("QDRANT_API_KEY", ""), "phase2_test_" + UUID.randomUUID());
        var query = List.of(1.0, 0.0);
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'fixture','local','COMPLETED')");
            long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            try {
                long now = System.currentTimeMillis();
                db.update("""
                        INSERT INTO online_video_sources
                        (media_id,platform,platform_video_id,original_url,status,comment_status,attempted_at_ms)
                        VALUES (?,'LOCAL','mine','local','NEW','SKIPPED',0)
                        """, id);
                var store = new OnlineSourceStore(db, event -> {});
                assertTrue(store.begin(id, now, true));
                assertTrue(store.saveVideo(id, now, new YouTubeClient.Video("自编标题", "自编简介", "测试", now)));
                store.finish(id, now, "OK", new YouTubeClient.Comments("OK", IntStream.range(0, 100)
                        .mapToObj(i -> new YouTubeClient.Comment("c" + i, "自编评论" + i, i, now - i)).toList()));
                String prefix = id + ":LOCAL:mine:" + store.read(id, 0, 1).fetchedAtMs() + ":";
                var plan = new SourcePlan(EnumSet.allOf(SourceType.class), false);
                assertTrue(new ApprovedSources(db, vectors, new YouTubeScope(""), "").read(id, plan).items().isEmpty());
                var onlyTitle = new ApprovedSources(db, vectors, new YouTubeScope(""), prefix + TITLE);
                assertEquals(1, onlyTitle.read(id, plan).items().size());
                var approved = new ApprovedSources(db, vectors, new YouTubeScope(""),
                        prefix + TITLE + "," + prefix + DESCRIPTION + "," + prefix + COMMENT);
                var snapshot = approved.read(id, plan);
                assertEquals(102, snapshot.items().size());
                assertTrue(approved.read(id + 1, plan).items().isEmpty());
                var embeddings = mock(EmbeddingUtils.class);
                when(embeddings.embed(anyString())).thenReturn(query);
                when(embeddings.embedBatch(anyList())).thenAnswer(call ->
                        Collections.nCopies(((List<?>) call.getArgument(0)).size(), query));
                var model = mock(DeepSeekUtils.class);
                when(model.planRetrieval(anyString())).thenReturn(new VideoRetrievalIntent("自编", List.of("自编"), List.of()));
                var retrieval = new VideoEvidenceRetrievalService(model, embeddings, vectors, mock(AgentTelemetry.class));
                var segment = new VideoContext.VideoSegment(60000, 120000, "自编旁白", List.of("自编字幕"), List.of());
                var chunks = List.of(new VideoChunk(0, 300000, "测试", List.of(), List.of(segment), query));
                retrieval.index(id, chunks);
                var hits = retrieval.search(id, "自编", chunks, plan, snapshot);
                assertEquals(7, hits.size());
                assertEquals(5, hits.stream().map(SourceEvidence::sourceType).distinct().count());
                assertEquals(3, hits.stream().filter(e -> e.sourceType() == COMMENT).count());
                assertTrue(hits.stream().allMatch(e -> e.sourceType().timed() ? e.startMs() == 60000
                        && e.endMs() == 120000 : e.startMs() == null && e.endMs() == null && e.publishedAtMs() != null));
                assertEquals(100, vectors.sourceScores(id, prefix + COMMENT, query).size());
                assertEquals(1, vectors.sourceScores(id, prefix + DESCRIPTION, query).size());
                assertTrue(vectors.sourceScores(id + 1, prefix + COMMENT, query).isEmpty());
                assertEquals(1, vectors.search(id, query, 10).size());
                clearInvocations(embeddings);
                retrieval.search(id, "自编", chunks, plan, snapshot);
                verify(embeddings, never()).embedBatch(anyList());
                onlyTitle.sweep();
                assertEquals(1, vectors.sourceScores(id, prefix + TITLE, query).size());
                assertTrue(vectors.sourceScores(id, prefix + COMMENT, query).isEmpty());
                assertTrue(store.begin(id, now + 31000, true));
                assertTrue(approved.read(id, plan).items().isEmpty());
                approved.refreshed(new ApprovedSources.Changed(id));
                assertTrue(vectors.sourceScores(id, prefix + TITLE, query).isEmpty());
                assertEquals(1, vectors.search(id, query, 10).size());

                var next = new VideoChunk(0, 300000, "新索引", List.of(), List.of(segment), query, "v2-test");
                vectors.upsert(id, List.of(next));
                assertEquals(1, vectors.search(id, query, 10).size());
                assertEquals(1, vectors.search(id, query, 10, "v2-test").size());
                assertTrue(vectors.search(id, query, 10, "unpublished").isEmpty());
                retrieval.index(id, List.of(next));
                assertTrue(vectors.search(id, query, 10).isEmpty());
                assertEquals(1, vectors.search(id, query, 10, "v2-test").size());

                assertTrue(store.saveVideo(id, now + 31000, new YouTubeClient.Video("新标题", "新简介", "测试", now)));
                store.finish(id, now + 31000, "OK", new YouTubeClient.Comments("OK", List.of()));
                assertTrue(approved.read(id, plan).items().isEmpty());
                String fresh = id + ":LOCAL:mine:" + store.read(id, 0, 1).fetchedAtMs() + ":TITLE";
                var renewed = new ApprovedSources(db, vectors, new YouTubeScope(""), fresh);
                retrieval.search(id, "新标题", List.of(), plan, renewed.read(id, plan));
                assertEquals(1, vectors.sourceScores(id, fresh, query).size());
                retrieval.index(id, List.of(new VideoChunk(0, 120000, "重建", List.of(),
                        List.of(segment), query, "v2-fresh")));
                assertEquals(1, vectors.sourceScores(id, fresh, query).size());
                assertTrue(vectors.search(id, query, 10, "v2-test").isEmpty());
                db.update("UPDATE online_video_sources SET fetched_at_ms=? WHERE media_id=?", now - OnlineSourceStore.TTL, id);
                assertTrue(renewed.read(id, plan).items().isEmpty());
                renewed.sweep();
                assertTrue(vectors.sourceScores(id, fresh, query).isEmpty());
                vectors.upsertSources(prefix + COMMENT, List.of(snapshot.items().getLast()), List.of(query));
                vectors.deleteMedia(id);
                assertTrue(vectors.search(id, query, 10).isEmpty());
                assertTrue(vectors.sourceScores(id, prefix + COMMENT, query).isEmpty());
            } finally {
                vectors.deleteMedia(id);
            }
        });
    }
}
