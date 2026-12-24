package com.example.server.source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OnlineSourceStoreTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SOURCE_TEST_DB_URL", matches = "jdbc:mysql://(localhost:3307/ai_video_analyzer_v4_test_[0-9]+|127[.]0[.]0[.]1:23306/ai_video_analyzer_it)[?].*")
    void bindingAndCommentReadinessAreIndependent() {
        var ds = new DriverManagerDataSource(System.getenv("SOURCE_TEST_DB_URL"),
                System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(ds);
        var store = new OnlineSourceStore(db, event -> {});
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'binding','','REFERENCE')");
            long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            var link = YouTubeLink.parse("https://youtu.be/BindTestA01");
            store.register(id, link);
            assertEquals(id, store.findYouTube(1, link.videoId()).id());
            assertNull(store.findYouTube(2, link.videoId()));
            assertNull(store.findYouTube(1, "bindTestA01"));
            long now = System.currentTimeMillis();
            assertTrue(store.begin(id, now, true));
            assertTrue(store.saveVideo(id, now, new YouTubeClient.Video("fixture", "description", "test", now)));
            store.finish(id, now, "OK", new YouTubeClient.Comments("OK", List.of()));
            var plan = com.example.server.service.SourcePlan.fallback("观众评价");
            var approved = new ApprovedSources(db, null, new YouTubeScope("1:BindTestA01:1:" + (now + 60000) + ":COMMENT"), "");
            assertFalse(store.completeReference(id, 2, link.videoId(), "x", "url", "hash"));
            assertFalse(store.completeReference(id, 1, "bindTestA01", "x", "url", "hash"));
            assertTrue(store.completeReference(id, 1, link.videoId(), "x", "url", "hash"));
            assertFalse(store.completeReference(id, 1, link.videoId(), "y", "other", "other"));
            assertTrue(approved.version(id, plan).isEmpty());
            db.update("INSERT INTO online_video_comments VALUES (?,?,?,?,?)", id, "fixture", "test", 0, now);
            assertEquals(1, approved.read(id, plan).items().size());
            assertTrue(new ApprovedSources(db, null, new YouTubeScope(""), "").version(id, plan).isEmpty());
            assertTrue(store.begin(id, now + 31000, true));
            assertTrue(approved.version(id, plan).isEmpty());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SOURCE_TEST_DB_URL", matches = "jdbc:mysql://(localhost:3307/ai_video_analyzer_v4_test_[0-9]+|127[.]0[.]0[.]1:23306/ai_video_analyzer_it)[?].*")
    void storesPagedSnapshotExpiresAndCascades() {
        var ds = new DriverManagerDataSource(System.getenv("SOURCE_TEST_DB_URL"),
                System.getenv("DB_USERNAME"), System.getenv("DB_PASSWORD"));
        var db = new JdbcTemplate(ds);
        var store = new OnlineSourceStore(db, event -> {});
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'test','','REFERENCE')");
            long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            long now = System.currentTimeMillis();
            store.register(id, YouTubeLink.parse("https://youtu.be/Abcd0123_-Z"));
            assertTrue(store.begin(id, now, true));
            assertFalse(store.begin(id, now + 1, true));
            var video = new YouTubeClient.Video("标题", "说明", "频道", now);
            assertTrue(store.saveVideo(id, now, video));
            var comments = new YouTubeClient.Comments("QUOTA", List.of(
                    new YouTubeClient.Comment("a","第一条",1,now - 1),
                    new YouTubeClient.Comment("A","第二条",2,now)));
            store.finish(id, now, "OK", comments);
            var first = store.read(id, 0, 1);
            assertEquals(video, first.video());
            assertEquals("QUOTA", first.commentStatus());
            assertTrue(first.hasMore());
            assertEquals("A", first.comments().getFirst().commentId());
            assertEquals("a", store.read(id, 1, 1).comments().getFirst().commentId());
            db.update("UPDATE online_video_sources SET fetched_at_ms=? WHERE media_id=?",
                    now - Duration.ofDays(2).toMillis(), id);
            assertNull(store.read(id, 0, 10).video());
            store.cleanup();
            assertEquals("EXPIRED", store.read(id, 0, 10).status());
            String count = "SELECT COUNT(*) FROM online_video_comments WHERE media_id=?";
            assertEquals(0, db.queryForObject(count, Integer.class, id));
            long next = now + 31000;
            assertTrue(store.begin(id, next, true));
            assertTrue(store.saveVideo(id, next, video));
            store.finish(id, next, "OK", comments);
            assertEquals(2, db.queryForObject(count, Integer.class, id));
            db.update("DELETE FROM media_files WHERE id=?", id);
            assertEquals(0, db.queryForObject(count, Integer.class, id));
            assertFalse(store.saveVideo(id, next, video));
        });
    }
}
