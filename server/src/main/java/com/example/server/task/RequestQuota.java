package com.example.server.task;

import com.example.server.common.ErrorCode;
import com.example.server.exception.BusinessException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

@Service
public class RequestQuota {
    private final StringRedisTemplate redis;
    private static final DefaultRedisScript<Long> TAKE = new DefaultRedisScript<>();
    static {
        TAKE.setLocation(new ClassPathResource("quota.lua"));
        TAKE.setResultType(Long.class);
    }

    public RequestQuota(StringRedisTemplate redis) { this.redis = redis; }

    public void analysis(long user) {
        take(List.of("quota:analysis:" + user, "quota:analysis:global"), "5", "30");
    }

    public void collect(String platform, long user, String video) {
        String bucket = "quota:collect:" + platform.toLowerCase(Locale.ROOT) + ":" + user;
        take(List.of(bucket, bucket + ":refresh:" + video), "10");
    }

    private void take(List<String> keys, String... rates) {
        Long allowed;
        try { allowed = redis.execute(TAKE, keys, (Object[]) rates); }
        catch (RuntimeException e) { throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "配额服务暂不可用"); }
        if (!Long.valueOf(1).equals(allowed)) throw new BusinessException(ErrorCode.RATE_LIMITED,
                Long.valueOf(-1).equals(allowed) ? "同一视频刷新请至少间隔 30 秒" : "请求过于频繁，请稍后再试");
    }
}
