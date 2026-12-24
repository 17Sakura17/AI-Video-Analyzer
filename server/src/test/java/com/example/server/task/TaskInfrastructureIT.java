package com.example.server.task;

import com.example.server.exception.BusinessException;
import com.example.server.utils.AnalysisTaskKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.example.server.service.TaskEventService;
import com.example.server.service.MediaService;
import com.example.server.service.VideoLibraryService;
import com.example.server.service.VideoLibraryService.Question;
import com.example.server.service.AnalysisVersions;
import com.example.server.entity.MediaFile;
import com.example.server.source.*;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskInfrastructureIT {
    private static final LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1", 26379);
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?allowPublicKeyRetrieval=true&useSSL=false", "test", "test-only");
    private static final JdbcTemplate db = new JdbcTemplate(source);
    private static final TaskStore store = new TaskStore(db, new ObjectMapper());
    private static StringRedisTemplate redis;

    @BeforeAll static void migrate() {
        Flyway.configure().dataSource(source).load().migrate();
        connection.setPassword("test-only");
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
    }
    @AfterAll static void close() { connection.destroy(); }

    @Test void lostSendAckThenImportExhaustionChargesOnceAndReleasesOnlyItsOwnReservation() throws Exception {
        var mq = mock(RocketMQTemplate.class);
        var events = mock(TaskEventService.class);
        var queue = new TaskQueue(store, redis, mq, events, "analysis-it", "import-it");
        var key = AnalysisTaskKeys.goalDigest(UUID.randomUUID().toString());
        var task = store.create(VideoTask.Kind.IMPORT, 1, key, "fixture");
        var charges = new AtomicInteger();
        var ack = new SendResult();
        ack.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend("import-it", task.envelope())).thenThrow(new IllegalStateException("ACK lost")).thenReturn(ack);
        queue.submit(task, null, null, charges::incrementAndGet);
        var dup = store.create(VideoTask.Kind.IMPORT, 1, key, "fixture");
        assertEquals(task.id(), queue.submit(dup, null, null, charges::incrementAndGet).id());
        db.update("UPDATE video_tasks SET next_send=NOW(3) WHERE task_id=?", task.id());
        queue.recover();
        verify(mq, times(2)).syncSend("import-it", task.envelope());
        var redisson = mock(RedissonClient.class);
        var lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        var runner = new TaskRunner(store, queue, redisson);
        var runs = new AtomicInteger();
        Runnable run = () -> runner.consume(task.envelope(), task.kind(), 2, input -> {
            runs.incrementAndGet();
            throw new IllegalStateException("temporary outage");
        });
        assertThrows(IllegalStateException.class, run::run);
        assertEquals(task.id(), redis.opsForValue().get(task.activeKey()));
        run.run();
        assertNull(redis.opsForValue().get(task.activeKey()));
        assertNull(store.live(key));
        assertNull(redis.opsForValue().get(task.completedKey()));
        redis.opsForValue().set(task.activeKey(), dup.id(), java.time.Duration.ofMinutes(1));
        run.run();
        assertEquals(dup.id(), redis.opsForValue().get(task.activeKey()));
        assertEquals(1, charges.get());
        assertEquals(2, runs.get());
        verify(lock, times(3)).unlock();
    }

    @Test void refreshFenceSeparatesConsumerRetryFromUserRefresh() {
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (1,'retry','','REFERENCE')");
            long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            var sources = new OnlineSourceStore(db, event -> {});
            sources.register(id, YouTubeLink.parse("https://youtu.be/RetryTest01"));
            long now = System.currentTimeMillis();
            assertTrue(sources.beginImport(id, now, true, "first"));
            sources.finish(id, now, "FAILED", new YouTubeClient.Comments("SKIPPED", List.of()));
            assertFalse(sources.begin(id, now + 1, true));
            assertFalse(sources.beginImport(id, now + 1, true, "other"));
            assertTrue(sources.beginImport(id, now + 2, true, "first"));
            sources.finish(id, now, "OK", new YouTubeClient.Comments("SKIPPED", List.of()));
            assertEquals("PENDING", sources.read(id, 0, 1).status());
        });
    }

    @Test void duplicateDeliveryCannotReopenTerminalOrOverwriteAttempt() {
        String key = AnalysisTaskKeys.goalDigest(UUID.randomUUID().toString());
        var task = store.create(VideoTask.Kind.ANALYSIS, 1, key, "goal");
        store.insert(task, 1L, "goal");
        assertEquals(task, store.live(key));
        assertTrue(store.claimSend(task.id()));
        assertFalse(store.claimSend(task.id()));
        store.sent(task);
        assertTrue(store.begin(task.id(), 1));
        assertFalse(store.begin(task.id(), 1));
        assertFalse(store.finish(task, null, "stale"));
        assertTrue(store.finish(store.get(task.id()), new VideoTask.Outcome("answer", true, "缺少评论"), null));
        assertFalse(store.begin(task.id(), 2));
        assertTrue(store.get(task.id()).terminal());
        assertEquals("answer", store.decode(store.live(key).result(), String.class));
        assertThrows(NoSuchElementException.class, () -> store.owned(2, task.id(), task.kind()));
    }

    @Test void onlyCurrentDeliveryAckDefersRecoveryOfRunningTask() {
        var task = store.create(VideoTask.Kind.ANALYSIS, 1, UUID.randomUUID().toString(), "goal");
        store.insert(task, 1L, "goal");
        assertTrue(store.begin(task.id(), 1));
        var running = store.get(task.id());
        String due = "UPDATE video_tasks SET next_send=NOW(3) WHERE task_id=?";
        String deferred = "SELECT next_send > TIMESTAMPADD(HOUR,1,NOW(3)) FROM video_tasks WHERE task_id=?";
        db.update(due, task.id());
        assertTrue(store.claimSend(task.id()));
        store.sent(task); // earlier attempt, same send count
        assertEquals(false, db.queryForObject(deferred, Boolean.class, task.id()));
        store.sent(running);
        assertEquals(true, db.queryForObject(deferred, Boolean.class, task.id()));
        db.update(due, task.id());
        assertTrue(store.claimSend(task.id()));
        store.sent(running); // same attempt, earlier send
        assertEquals(false, db.queryForObject(deferred, Boolean.class, task.id()));
        assertTrue(store.finish(running, new VideoTask.Outcome("answer", false, "ok"), null));
    }

    @Test void mapRestartsAtCWithColdRedisAndRollbackNeverPublishes() {
        String key = AnalysisTaskKeys.goalDigest(UUID.randomUUID().toString());
        var stages = new TaskStages(db, redis, store);
        var calls = new ArrayList<String>();
        Runnable maps = () -> List.of("A","B","C").forEach(video ->
                stages.resume(key, video, String.class, () -> {
                    calls.add(video);
                    if (calls.size() == 3) throw new IllegalStateException();
                    return video;
                }));
        assertThrows(IllegalStateException.class, maps::run);
        for (String video : List.of("A","B")) redis.delete("video:stage:" + key + ":" + video);
        maps.run();
        assertEquals(List.of("A","B","C","C"), calls);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            stages.resume(key, "D", String.class, () -> "rolled back");
            tx.setRollbackOnly();
        });
        assertEquals("fresh", stages.resume(key, "D", String.class, () -> "fresh"));
    }

    @Test void unorderedContentReusesButRolesGrantsAndMembershipChangeIdentity() {
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            db.update("INSERT INTO users(username,password,nickname) VALUES (?,'it','it')", "it-" + System.nanoTime());
            long owner = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            var media = mock(MediaService.class);
            var approved = mock(ApprovedSources.class);
            when(approved.version(anyLong(), any())).thenReturn("");
            var libraries = new VideoLibraryService(db, media, approved, false, new AnalysisVersions("ctx","v2","test"));
            long library = libraries.create(owner, "identity-test").id();
            var ids = new ArrayList<Long>();
            for (String hash : List.of("a".repeat(32), "b".repeat(32))) {
                db.update("INSERT INTO media_files(user_id,filename,file_path,status) VALUES (?,'id','file','COMPLETED')", owner);
                long id = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                var entry = new MediaFile();
                entry.setId(id);
                entry.setUserId(owner);
                entry.setContentHash(hash);
                entry.setStatus("COMPLETED");
                when(media.requireOwnedEntry(id, owner)).thenReturn(entry);
                libraries.change(owner, library, id, true);
                ids.add(id);
            }
            var question = new Question(ids, "比较要点");
            var selected = libraries.select(owner, library, question);
            assertEquals(selected.key(), libraries.select(owner, library, new Question(ids.reversed(), "比较要点")).key());
            assertNotEquals(libraries.select(owner, library, new Question(ids, "比较要点", true)).key(),
                    libraries.select(owner, library, new Question(ids.reversed(), "比较要点", true)).key());
            assertNotEquals(libraries.select(owner, library, new Question(ids, "以第一个为主")).key(),
                    libraries.select(owner, library, new Question(ids.reversed(), "以第一个为主")).key());
            assertThrows(NoSuchElementException.class, () -> libraries.select(owner + 1, library, question));
            when(approved.version(eq(ids.getFirst()), any())).thenReturn("snapshot:COMMENT");
            assertNotEquals(selected.key(), libraries.select(owner, library, question).key());
            when(approved.version(eq(ids.getFirst()), any())).thenReturn("");
            libraries.change(owner, library, ids.getFirst(), false);
            assertThrows(SecurityException.class, () -> libraries.select(owner, library, question));
            libraries.change(owner, library, ids.getFirst(), true);
            assertNotEquals(selected.key(), libraries.select(owner, library, question).key());
        });
    }

    @Test void independentAtomicQuotasAndRefresh() throws Exception {
        var quota = new RequestQuota(redis);
        long user = System.nanoTime();
        quota.collect("youtube", user, "one");
        assertThrows(BusinessException.class, () -> quota.collect("YOUTUBE", user, "one"));
        for (int i = 0; i < 9; i++) quota.collect("youtube", user, "" + i);
        assertThrows(BusinessException.class, () -> quota.collect("youtube", user, "last"));
        AtomicInteger accepted = new AtomicInteger();
        try (var workers = Executors.newFixedThreadPool(10)) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 30; i++) results.add(workers.submit(() -> {
                try { quota.analysis(user); accepted.incrementAndGet(); }
                catch (BusinessException rejected) { assertTrue(rejected.getMessage().contains("频繁")); }
            }));
            for (var result : results) result.get();
        }
        assertEquals(5, accepted.get());
        quota.collect("bilibili", user, "one");
    }
}
