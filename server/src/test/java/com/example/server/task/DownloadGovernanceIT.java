package com.example.server.task;

import com.example.server.common.ErrorCode;
import com.example.server.consumer.VideoImportConsumer;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.service.MediaIngestService;
import com.example.server.service.TaskEventService;
import com.example.server.service.VideoImportDispatchService;
import com.example.server.source.OnlineSourceService;
import com.example.server.source.YouTubeLink;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.spring.support.RocketMQMessageConverter;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static com.example.server.service.VideoImportDispatchService.Type.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run only against scripts/compose.integration.yml. No external video, data or AI calls. */
class DownloadGovernanceIT {
    private static final DriverManagerDataSource source = new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:23306/ai_video_analyzer_it?allowPublicKeyRetrieval=true&useSSL=false", "test", "test-only");
    private static final JdbcTemplate db = new JdbcTemplate(source);
    private static final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
    private static final LettuceConnectionFactory connection = new LettuceConnectionFactory("127.0.0.1", 26379);
    private static StringRedisTemplate redis;
    private static RedissonClient node1, node2;
    private static final DownloadLimits DEFAULT = new DownloadLimits(3,3,1,3,30,5_000_000_000L,5);
    private final long user = ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
    private final TaskStore store = new TaskStore(db, new ObjectMapper());
    private final RequestQuota quota = new RequestQuota(redis);
    private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    private final TaskEventService events = new TaskEventService(redis, new ObjectMapper(), store);
    private final TaskQueue queue = new TaskQueue(store, redis, mq, events, "analysis-it", "import-it");
    private final MediaIngestService ingest = mock(MediaIngestService.class);
    private final OnlineSourceService sources = mock(OnlineSourceService.class);

    private static RedissonClient node() {
        var config = new Config().setThreads(2).setNettyThreads(2);
        config.useSingleServer().setAddress("redis://127.0.0.1:26379").setPassword("test-only")
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(8);
        return Redisson.create(config);
    }

    @BeforeAll static void setup() {
        Flyway.configure().dataSource(source).load().migrate();
        connection.setPassword("test-only");
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        node1 = node();
        node2 = node();
    }

    @AfterAll static void close() {
        node1.shutdown();
        node2.shutdown();
        connection.destroy();
    }

    @BeforeEach void configure() {
        var ack = new SendResult();
        ack.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend(eq("import-it"), any(VideoTask.Message.class))).thenReturn(ack);
        when(ingest.mayObtain(anyLong(), any())).thenReturn(true);
        when(ingest.validateUrl(anyString())).thenAnswer(i -> i.getArgument(0));
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM video_tasks WHERE user_id BETWEEN ? AND ?", user, user+100);
        db.update("DELETE FROM download_daily WHERE user_id BETWEEN ? AND ?", user, user+100);
    }

    private DownloadAdmission gate(DownloadLimits limits, RedissonClient node) {
        return new DownloadAdmission(db, store, quota, limits, node, new DownloadTraffic(db, limits, manager), manager);
    }

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path downloadRoot;

    private DownloadWorkspace workspace() {
        return new DownloadWorkspace(store, new DownloadTraffic(db,DEFAULT,manager), downloadRoot.toString(), 24);
    }

    private VideoImportDispatchService worker(RedissonClient node) {
        return new VideoImportDispatchService(ingest, sources, store, queue, gate(DEFAULT,node),
                new DownloadTraffic(db,DEFAULT,manager), events, workspace());
    }

    private VideoTask candidate(long owner) {
        return store.create(VideoTask.Kind.IMPORT, owner, UUID.randomUUID().toString(), "fixture");
    }

    private VideoTask running(DownloadLimits limits) {
        var t = candidate(user);
        gate(limits,node1).insert(t,true,null);
        assertTrue(store.begin(t.id(),1));
        return store.get(t.id());
    }

    private long balance(String bucket) {
        return Long.parseLong((String)redis.opsForHash().get(bucket, "balance"));
    }

    private long used() {
        return db.queryForObject("SELECT SUM(used_bytes) FROM download_daily WHERE user_id=?",Long.class,user);
    }

    private long held() {
        return db.queryForObject("SELECT SUM(download_reserved) FROM video_tasks WHERE user_id=?",Long.class,user);
    }

    private int count() {
        return db.queryForObject("SELECT COUNT(*) FROM video_tasks WHERE download_pending AND user_id BETWEEN ? AND ?",
                Integer.class,user,user+100);
    }

    private static void race(int size, IntConsumer submit) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(Math.min(12,size))) {
            var done = new ArrayList<Future<?>>();
            for (int i=0; i<size; i++) {
                int index = i;
                done.add(pool.submit(() -> { start.await(); submit.accept(index); return null; }));
            }
            start.countDown();
            for (var f : done) f.get(20,TimeUnit.SECONDS);
        }
    }

    @Test void twoNodesNeverExceedThreeOrThirtyAndCancellationFreesOne() throws Exception {
        var gates = List.of(gate(DEFAULT,node1), gate(DEFAULT,node2));
        var denied = new AtomicInteger();
        race(12, i -> {
            try { gates.get(i%2).insert(candidate(user),true,null); }
            catch (BusinessException error) {
                assertEquals(DownloadLimits.USER_LIMIT,error.getMessage());
                denied.incrementAndGet();
            }
        });
        assertEquals(9,denied.get());
        assertEquals(3,count());
        denied.set(0);
        race(37, i -> {
            try { gates.get(i%2).insert(candidate(user+1+i),true,null); }
            catch (BusinessException error) {
                assertEquals(DownloadLimits.GLOBAL_LIMIT,error.getMessage());
                denied.incrementAndGet();
            }
        });
        assertEquals(10,denied.get());
        assertEquals(30,count());
        var last = candidate(user+50);
        var full = assertThrows(BusinessException.class, () -> gates.getFirst().insert(last,true,"unique"));
        assertEquals(ErrorCode.SERVICE_UNAVAILABLE,full.errorCode());
        assertFalse(redis.hasKey("quota:download:"+last.user()));
        assertFalse(redis.hasKey("quota:collect:youtube:"+last.user()));
        var id = db.queryForObject("SELECT task_id FROM video_tasks WHERE user_id=? LIMIT 1",String.class,user);
        assertThrows(NoSuchElementException.class, () -> worker(node1).cancel(user+1,id));
        worker(node1).cancel(user,id);
        assertEquals(29,count());
        gates.getLast().insert(last,true,"unique");
        assertEquals(30,count());
        System.out.println("admission: per-user 3/12, global 30/40; cancel + readmit 30");
    }

    @Test void refillAndCombinedQuotaRollbackAreIndependent() {
        var service = gate(DEFAULT,node1);
        String bucket = "quota:download:"+user;
        String collection = "quota:collect:youtube:"+user;
        quota.collect("youtube",user,"recent");
        assertThrows(BusinessException.class, () -> service.insert(candidate(user),true,"recent"));
        assertFalse(redis.hasKey(bucket));
        for (int i=0; i<3; i++) {
            var t = candidate(user);
            service.insert(t,true,null);
            assertTrue(store.finish(t,null,"permanent"));
        }
        var fourth = candidate(user);
        long before = balance(collection);
        assertEquals(DownloadLimits.RATE_LIMIT,assertThrows(BusinessException.class,
                () -> service.insert(fourth,true,"other")).getMessage());
        assertEquals(before,balance(collection));
        assertFalse(redis.hasKey(collection+":refresh:other"));
        assertEquals(0,count());
        assertThrows(NoSuchElementException.class, () -> store.get(fourth.id()));
        quota.analysis(user);
        // Advance one bucket clock by 20 s without sleeping.
        redis.opsForHash().increment(bucket,"time",-20_000L);
        service.insert(fourth,true,"other");
        assertTrue(balance(bucket)<60_000);
        assertTrue(redis.getExpire(bucket)>0);
    }

    @Test void transactionAbortRefundsBothTokensAndOwnFenceOnly() {
        var tx = new TransactionTemplate(manager);
        var t = candidate(user);
        tx.executeWithoutResult(status -> {
            store.insert(t,null,null,true);
            quota.reserve(t,DEFAULT,true,"a");
            assertEquals(120_000,balance("quota:download:"+user));
            status.setRollbackOnly();
        });
        assertEquals(0,count());
        assertEquals(180_000,balance("quota:download:"+user));
        assertEquals(600_000,balance("quota:collect:youtube:"+user));
        assertFalse(redis.hasKey("quota:collect:youtube:"+user+":refresh:a"));
        var duplicate = candidate(user);
        gate(DEFAULT,node1).insert(duplicate,true,null);
        long before = balance("quota:download:"+user);
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> gate(DEFAULT,node2).insert(duplicate,true,null));
        assertEquals(before,balance("quota:download:"+user));
    }

    @Test void duplicateRequestPlayableMappedAndReferenceSkipDownloadCharges() throws Exception {
        var first = worker(node1);
        var second = worker(node2);
        var link = YouTubeLink.parse("https://youtu.be/Abcd0123_-Z");
        var ids = ConcurrentHashMap.<String>newKeySet();
        race(8,i -> ids.add((i%2 == 0 ? first : second).submit(user, link, AVAILABLE).importTaskId()));
        assertEquals(1,ids.size());
        assertEquals(1,count());
        assertEquals(120_000,balance("quota:download:"+user));
        var file = new MediaFile();
        file.setId(28L);
        file.setStatus("COMPLETED");
        when(sources.existing(link,user)).thenReturn(file);
        when(sources.imported(link,user,28L)).thenReturn(file);
        when(ingest.playable(file)).thenReturn(true);
        when(sources.collectImport(anyLong(),anyString(),anyBoolean(),anyString()))
                .thenReturn(CompletableFuture.completedFuture("SKIPPED"));
        var task = store.get(ids.iterator().next());
        var consumer = new VideoImportConsumer(new TaskRunner(store,queue,node1),first);
        consumer.onMessage(task.envelope());
        consumer.onMessage(task.envelope());
        assertEquals(180_000,balance("quota:download:"+user));
        assertEquals(28L,first.submit(user,link,ORIGINAL).mediaId());
        assertEquals(0,count());
        when(ingest.mapped(user+1,link)).thenReturn(true);
        assertFalse(first.submit(user+1,link,ORIGINAL).cancellable());
        when(sources.needsCollection(link,user+2)).thenReturn(true);
        assertFalse(first.submit(user+2,link,REFERENCE).cancellable());
        assertTrue(redis.hasKey("quota:collect:youtube:"+(user+2)));
        assertFalse(redis.hasKey("quota:download:"+(user+1)));
        assertFalse(redis.hasKey("quota:download:"+(user+2)));
        verify(ingest,never()).obtainOriginal(anyLong(),any(),any(),any());
        assertEquals(0,count());
    }

    @Test void busySlotDefersWithoutAttemptAndLateAckCannotHideIt() throws Exception {
        var a = worker(node1);
        var b = worker(node2);
        var t1 = store.get(a.submitUrl(user,"https://example.org/a").importTaskId());
        var t2 = store.get(b.submitUrl(user,"https://example.org/b").importTaskId());
        var other = store.get(b.submitUrl(user+1,"https://example.org/c").importTaskId());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var concurrent = new AtomicInteger();
        var peak = new AtomicInteger();
        when(ingest.ingestUrl(anyString(),anyLong(),any(),anyString())).thenAnswer(call -> {
            long owner = call.getArgument(1);
            if (owner == user) peak.accumulateAndGet(concurrent.incrementAndGet(),Math::max);
            if (call.getArgument(0).equals("https://example.org/a")) {
                entered.countDown();
                assertTrue(release.await(10,TimeUnit.SECONDS));
            }
            call.<DownloadTraffic.Meter>getArgument(2).finish(100);
            if (owner == user) concurrent.decrementAndGet();
            var file = new MediaFile();
            file.setId(1L);
            return file;
        });
        var c1 = new VideoImportConsumer(new TaskRunner(store,queue,node1),a);
        var c2 = new VideoImportConsumer(new TaskRunner(store,queue,node2),b);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var future = pool.submit(() -> c1.onMessage(t1.envelope()));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                c2.onMessage(t1.envelope()); // duplicated in-flight delivery
                c2.onMessage(t2.envelope());
                assertEquals(0,store.get(t2.id()).attempts());
                assertEquals(TaskStage.WAITING_DOWNLOAD,store.get(t2.id()).event().stage());
                store.sent(new VideoTask(t2.id(), t2.key(), t2.kind(), user, t2.request(), t2.event(), null, 0, 0));
                assertTrue(db.queryForObject("SELECT next_send < TIMESTAMPADD(MINUTE,1,NOW(3)) FROM video_tasks WHERE task_id=?",
                        Boolean.class,t2.id()));
                c2.onMessage(other.envelope());
                assertTrue(store.get(other.id()).terminal());
                assertEquals(2,count());
            } finally { release.countDown(); }
            future.get();
        }
        db.update("UPDATE video_tasks SET next_send=NOW(3) WHERE task_id=?",t2.id());
        queue.recover();
        c2.onMessage(t2.envelope());
        assertTrue(store.get(t2.id()).terminal());
        assertEquals(1,store.get(t2.id()).attempts());
        assertEquals(1,peak.get());
        assertEquals(0,count());
        assertEquals(200,used());
        assertEquals(0,held());
        System.out.println("download slots: same-user peak="+peak.get()+", attempts while waiting=0, other user completed");
    }

    @Test void redeliveryAfterLostAckAndRealFailureOnlyChargesOneSubmission() throws Exception {
        var w = worker(node1);
        var ack = new SendResult();
        ack.setSendStatus(SendStatus.SEND_OK);
        when(mq.syncSend(eq("import-it"),any(VideoTask.Message.class)))
                .thenThrow(new IllegalStateException("lost ack")).thenReturn(ack);
        var t = store.get(w.submitUrl(user,"https://example.org/one").importTaskId());
        db.update("UPDATE video_tasks SET next_send=NOW(3) WHERE task_id=?",t.id());
        queue.recover();
        verify(mq,times(2)).syncSend("import-it",t.envelope());
        when(ingest.ingestUrl(anyString(),anyLong(),any(),anyString())).thenAnswer(call -> {
            call.<DownloadTraffic.Meter>getArgument(2).observe(17);
            throw new IllegalStateException("broken link");
        });
        var c = new VideoImportConsumer(new TaskRunner(store,queue,node1),w);
        assertThrows(IllegalStateException.class, () -> c.onMessage(t.envelope()));
        assertEquals(1,count());
        assertEquals(TaskStage.RETRYING,store.get(t.id()).event().stage());
        assertEquals(0,held());
        c.onMessage(t.envelope());
        c.onMessage(t.envelope());
        assertEquals(2,store.get(t.id()).attempts());
        assertEquals(TaskStatus.State.FAILED,store.get(t.id()).event().state());
        assertEquals(34,used());
        assertEquals(0,count());
        assertEquals(120_000,balance("quota:download:"+user));
        assertFalse(redis.hasKey(t.activeKey()));
        assertFalse(node2.getLock("lock:download:"+user+":0").isLocked());
    }

    @Test void recoveredCounterOnlySettlesUnreportedTailAndOneSubmission() throws Exception {
        var worker = worker(node1);
        var original = store.get(worker.submitUrl(user,"https://example.org/resume").importTaskId());
        var consumer = new VideoImportConsumer(new TaskRunner(store,queue,node2),worker(node2));
        var dir = workspace().directory(original.id());
        var partial = dir.resolve("track.mp4.part");
        try (var lease = workspace().tryAcquire(original)) {
            assertNotNull(lease);
            assertTrue(store.begin(original.id(),1));
            var started = store.get(original.id());
            new DownloadTraffic(db, DEFAULT, manager).open(started).observe(70);
            java.nio.file.Files.write(partial, new byte[80]);
            java.nio.file.Files.writeString(dir.resolve("bytes-1"), "80");
        }
        assertEquals(70,used());
        when(ingest.ingestUrl(anyString(),anyLong(),any(),anyString())).thenAnswer(call -> {
            var meter = call.<DownloadTraffic.Meter>getArgument(2);
            assertEquals(original.id(),meter.taskId());
            assertEquals(80,java.nio.file.Files.size(partial));
            assertEquals(80,used());
            meter.finish(20);
            var media = new MediaFile();
            media.setId(12L);
            return media;
        });
        consumer.onMessage(original.envelope());
        assertEquals(TaskStatus.State.COMPLETED,store.get(original.id()).event().state());
        assertFalse(java.nio.file.Files.exists(dir));
        assertEquals(100,used());
        assertEquals(0,held());
        assertEquals(120_000,balance("quota:download:"+user));
    }

    @Test void savedUrlAfterWorkerExitUsesReceiptBeforeOpeningAnotherMeter() throws Exception {
        var worker = worker(node1);
        var t = store.get(worker.submitUrl(user,"https://example.org/completed").importTaskId());
        assertTrue(store.begin(t.id(),1));
        try (var meter = new DownloadTraffic(db, DEFAULT, manager).open(store.get(t.id()))) {
            meter.finish(71);
        }
        var file = new MediaFile();
        file.setId(12L);
        when(ingest.savedImport(user,t.id())).thenReturn(file);
        when(ingest.playable(file)).thenReturn(true);
        new VideoImportConsumer(new TaskRunner(store, queue, node2),worker(node2)).onMessage(t.envelope());
        verify(ingest,never()).ingestUrl(anyString(),anyLong(),any(),anyString());
        assertEquals(TaskStatus.State.COMPLETED,store.get(t.id()).event().state());
        assertEquals(71,used());
        assertEquals(0,held());
        assertEquals(0,count());
    }

    @Test void unknownSizeOverrunAndCancellationSettleOnce() {
        var small = new DownloadLimits(3,3,1,3,30,100,5);
        var ledger = new DownloadTraffic(db,small,manager);
        var task = running(small);
        try (var meter = ledger.open(task)) {
            meter.observe(60);
            meter.observe(60);
            assertEquals(60,used());
            assertEquals(40,held());
            assertEquals(DownloadLimits.DAILY_LIMIT,assertThrows(TaskRunner.Rejected.class,
                    () -> meter.observe(104)).getMessage());
        }
        assertEquals(104,used());
        assertEquals(0,held());
        store.finish(task,null,DownloadLimits.DAILY_LIMIT);
        assertEquals(DownloadLimits.DAILY_LIMIT,assertThrows(BusinessException.class,
                () -> gate(small,node1).insert(candidate(user),true,null)).getMessage());
        assertEquals(120_000,balance("quota:download:"+user));
        var another = running(DEFAULT);
        try (var meter = new DownloadTraffic(db,DEFAULT,manager).open(another)) {
            meter.observe(25);
            worker(node1).cancel(user,another.id());
            assertEquals(0,count());
            assertEquals(0,held());
            assertThrows(TaskRunner.Rejected.class,() -> meter.observe(27));
        }
        assertEquals(131,used());
        assertFalse(store.finish(another,new VideoTask.Outcome(9L,false,"late"),null));
    }

    @Test void configuredParallelSlotsDoNotReserveTheSameBytes() throws Exception {
        var two = new DownloadLimits(3,3,2,3,30,100,5);
        var a = running(two);
        var b = running(two);
        var ledger = new DownloadTraffic(db,two,manager);
        try (var slot1 = gate(two,node1).tryPermit(a);
             var slot2 = gate(two,node2).tryPermit(b);
             var one = ledger.open(a);
             var other = ledger.open(b)) {
            assertNotNull(slot1);
            assertNotNull(slot2);
            assertEquals(100,held());
            assertEquals(50,other.remaining());
            one.observe(36);
            assertEquals(100,held()+used());
            other.finish(50);
            one.finish(50);
            assertFalse(store.cancelDownload(user,a.id()));
        }
        assertEquals(100,used());
        assertEquals(0,held());
    }

    @Test void restartAndColdRedisRecoverPendingAndFenceStaleAttempt() {
        var t = running(DEFAULT);
        var old = new DownloadTraffic(db,DEFAULT,manager).open(t);
        old.observe(12);
        long previous = held();
        assertTrue(previous > 0);
        redis.delete(t.activeKey());
        var recovered = new TaskStore(db,new ObjectMapper());
        assertEquals(t.id(),recovered.live(t.key()).id());
        assertEquals(1,count());
        assertTrue(recovered.begin(t.id(),2));
        assertEquals(0,held());
        var next = recovered.get(t.id());
        try (var fresh = new DownloadTraffic(db,DEFAULT,manager).open(next)) {
            assertThrows(TaskRunner.Rejected.class,() -> old.observe(13));
            old.close();
            assertEquals(previous,held());
            fresh.finish(8);
        }
        assertEquals(20,used());
        assertTrue(recovered.finish(next,new VideoTask.Outcome(1L,false,"ok"),null));
        assertEquals(0,count());
    }

    @Test void beijingRolloverChargesOnlyNewBytesAfterMidnight() {
        var t = running(DEFAULT);
        Clock clock = mock(Clock.class);
        when(clock.withZone(any())).thenReturn(clock);
        when(clock.getZone()).thenReturn(ZoneId.of("Asia/Shanghai"));
        when(clock.instant()).thenReturn(Instant.parse("2026-12-22T15:59:59Z"));
        try (var meter = new DownloadTraffic(db,DEFAULT,manager,clock).open(t)) {
            meter.observe(30);
            when(clock.instant()).thenReturn(Instant.parse("2026-12-22T16:00:01Z"));
            meter.finish(90);
        }
        assertEquals(List.of(30L,60L), db.queryForList(
                "SELECT used_bytes FROM download_daily WHERE user_id=? ORDER BY billing_day",Long.class,user));
    }

    @Test @EnabledIfEnvironmentVariable(named="IT_ROCKETMQ", matches="true")
    void brokerRedeliversAFailedImportWithoutRechargingAdmission() throws Exception {
        String topic = "it_import_" + user;
        String nameServer = "127.0.0.1:29876";
        var producer = new DefaultMQProducer("send_" + user);
        producer.setNamesrvAddr(nameServer);
        var template = new RocketMQTemplate();
        template.setProducer(producer);
        template.setMessageConverter(new RocketMQMessageConverter().getMessageConverter());
        var transport = new DefaultMQPushConsumer("receive_" + user);
        transport.setNamesrvAddr(nameServer);
        transport.setConsumeThreadMin(1);
        transport.setConsumeThreadMax(2);
        transport.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        transport.subscribe(topic,"*");
        var liveQueue = new TaskQueue(store,redis,template,events,"analysis-it",topic);
        var dispatch = new VideoImportDispatchService(ingest,sources,store,liveQueue,gate(DEFAULT,node1),
                new DownloadTraffic(db,DEFAULT,manager),events,workspace());
        var handler = new VideoImportConsumer(new TaskRunner(store,liveQueue,node1),dispatch);
        var success = new CountDownLatch(1);
        var deliveries = new CopyOnWriteArrayList<Integer>();
        var calls = new AtomicInteger();
        var saved = new MediaFile();
        saved.setId(55L);
        when(ingest.playable(saved)).thenReturn(true);
        when(ingest.ingestUrl(anyString(),anyLong(),any(),anyString())).thenAnswer(call -> {
            var meter = call.<DownloadTraffic.Meter>getArgument(2);
            var part = workspace().directory(meter.taskId()).resolve("track.mp4.part");
            if (calls.incrementAndGet() == 1) {
                java.nio.file.Files.write(part, new byte[7]);
                meter.observe(7);
                throw new IllegalStateException("simulated disconnect");
            }
            assertEquals(7,java.nio.file.Files.size(part));
            meter.finish(11);
            return saved;
        });
        transport.registerMessageListener((MessageListenerConcurrently)
                (messages,ctx) -> {
            var envelope = messages.getFirst();
            deliveries.add(envelope.getReconsumeTimes());
            var msg = store.decode(new String(envelope.getBody(),java.nio.charset.StandardCharsets.UTF_8),
                    VideoTask.Message.class);
            try {
                handler.onMessage(msg);
                success.countDown();
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            } catch (IllegalStateException retry) {
                ctx.setDelayLevelWhenNextConsume(1);
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        });
        try {
            template.afterPropertiesSet();
            var id = dispatch.submitUrl(user,"https://example.org/redelivery").importTaskId();
            transport.start();
            assertTrue(success.await(40,TimeUnit.SECONDS), "broker deliveries " + deliveries);
            assertEquals(List.of(0,1), deliveries);
            assertEquals(TaskStatus.State.COMPLETED,store.get(id).event().state());
            assertEquals(2,store.get(id).attempts());
            assertEquals(120_000,balance("quota:download:"+user));
            assertEquals(0,count());
            assertEquals(18,used());
            assertFalse(java.nio.file.Files.exists(workspace().directory(id)));
            assertEquals(0,held());
            System.out.println("RocketMQ reconsumeTimes="+deliveries+", charged bytes=18, submission tokens=1");
        } finally {
            transport.shutdown();
            template.destroy();
        }
    }
}
