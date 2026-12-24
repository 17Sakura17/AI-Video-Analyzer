package com.example.server.task;

import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
public class RequestQuota {
    private static final Logger log = LoggerFactory.getLogger(RequestQuota.class);
    private final StringRedisTemplate redis;
    private static final DefaultRedisScript<Long> TAKE = script("quota.lua");
    private static final DefaultRedisScript<Long> REFUND = script("refund-import.lua");
    private static DefaultRedisScript<Long> script(String name) {
        var lua = new DefaultRedisScript<Long>();
        lua.setLocation(new ClassPathResource(name));
        lua.setResultType(Long.class);
        return lua;
    }

    private record Bucket(String key, int capacity, int refill) {}
    public RequestQuota(StringRedisTemplate redis) { this.redis = redis; }

    public void analysis(long user) {
        take(List.of(new Bucket("quota:analysis:" + user, 5, 5),
                new Bucket("quota:analysis:global", 30, 30)), null, "");
    }

    public void collect(String platform, long user, String video) {
        var bucket = collection(platform, user);
        take(List.of(bucket), bucket.key() + ":refresh:" + video, "");
    }

    private Bucket collection(String platform, long user) {
        return new Bucket("quota:collect:" + platform.toLowerCase(Locale.ROOT) + ":" + user, 10, 10);
    }

    private Bucket download(long user, DownloadLimits limits) {
        return new Bucket("quota:download:" + user, limits.capacity(), limits.refill());
    }

    // Invoked last in the SQL transaction, after the unique insert and backlog check.
    void reserve(VideoTask task, DownloadLimits limits, boolean remote, String collectVideo) {
        var buckets = new ArrayList<Bucket>();
        if (remote) buckets.add(download(task.user(), limits));
        String fence = null;
        if (collectVideo != null) {
            var bucket = collection("youtube", task.user());
            buckets.add(bucket);
            fence = bucket.key() + ":refresh:" + collectVideo;
        }
        if (buckets.isEmpty()) return;
        String refresh = fence;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) refund(task.id(), buckets, refresh);
            }
        });
        take(buckets, refresh, task.id());
    }

    void refundUnusedDownload(VideoTask task, DownloadLimits limits) {
        refund(task.id(), List.of(download(task.user(), limits)), null);
    }

    private String receipt(String id) { return "quota:import:receipt:" + id; }

    private void refund(String id, List<Bucket> buckets, String fence) {
        var keys = new ArrayList<>(List.of(receipt(id)));
        var args = new ArrayList<>(List.of(id));
        for (Bucket bucket : buckets) {
            keys.add(bucket.key());
            args.add(Integer.toString(bucket.capacity()));
        }
        if (fence != null) keys.add(fence);
        try { redis.execute(REFUND, keys, args.toArray()); }
        catch (RuntimeException e) { log.warn("import_quota_refund_failed id={}", id); }
    }

    private void take(List<Bucket> buckets, String fence, String id) {
        var keys = new ArrayList<String>();
        var args = new ArrayList<>(List.of(Integer.toString(buckets.size()), fence == null ? "0" : "1", id));
        for (var b : buckets) {
            keys.add(b.key());
            args.add(Integer.toString(b.capacity()));
            args.add(Integer.toString(b.refill()));
        }
        if (fence != null) keys.add(fence);
        if (!id.isEmpty()) keys.add(receipt(id));
        Long result;
        try { result = redis.execute(TAKE, keys, args.toArray()); }
        catch (RuntimeException e) { throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "配额服务暂不可用"); }
        if (Long.valueOf(1).equals(result)) return;
        if (result == null) throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "配额服务暂不可用");
        if (result == -1) throw new BusinessException(ErrorCode.RATE_LIMITED, "同一视频刷新请至少间隔 30 秒");
        boolean download = result == -2 && keys.getFirst().startsWith("quota:download:");
        throw new BusinessException(ErrorCode.RATE_LIMITED, download ? DownloadLimits.RATE_LIMIT : "请求过于频繁，请稍后再试");
    }
}
