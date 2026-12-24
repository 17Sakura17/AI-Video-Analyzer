package com.example.server.task;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record DownloadLimits(
        @Value("${downloads.capacity}") int capacity,
        @Value("${downloads.refill-per-minute}") int refill,
        @Value("${downloads.user-concurrency}") int concurrency,
        @Value("${downloads.user-pending}") int userPending,
        @Value("${downloads.global-pending}") int globalPending,
        @Value("${downloads.daily-bytes}") long dailyBytes,
        @Value("${downloads.defer-seconds}") int deferSeconds) {
    public DownloadLimits {
        if (capacity < 1 || refill < 1 || concurrency < 1 || userPending < 1
                || globalPending < 1 || dailyBytes < 1 || deferSeconds < 1)
            throw new IllegalArgumentException("下载额度和等待时间必须为正数");
    }

    public static final String DAILY_LIMIT = "今日下载流量额度不足";
    public static final String RATE_LIMIT = "下载请求过于频繁，请稍后重试";
    public static final String USER_LIMIT = "当前用户待处理下载任务已达上限";
    public static final String GLOBAL_LIMIT = "系统下载任务繁忙，请稍后重试";
}
