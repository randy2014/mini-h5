package com.mini.novel.media.support;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 媒体处理线程池：低并发（默认 1-2），守护性质，避免与读流量抢资源。
 * 由 application @EnableAsync 生效，@Async("mediaProcessExecutor") 引用。
 */
@Configuration
public class MediaExecutorConfig {

    @Bean("mediaProcessExecutor")
    public Executor mediaProcessExecutor(
            @Value("${app.media.process-core-pool:1}") int core,
            @Value("${app.media.process-max-pool:2}") int max) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("media-process-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 多媒体采集「转化」线程池：下载 + 视频登记（视频转码仍在 mediaProcessExecutor）。
     * 默认同时跑 2 个批次（core 2；队列满时可扩到 4），允许多个「批量转化」任务并行/排队。
     * 队列满时拒绝（AbortPolicy），由 MediaCollectServiceImpl 把内存任务标记失败，
     * 避免把下载任务回落到 HTTP 请求线程上长时间阻塞。
     */
    @Bean("mediaCollectExecutor")
    public Executor mediaCollectExecutor(
            @Value("${app.media.collect-core-pool:2}") int core,
            @Value("${app.media.collect-max-pool:4}") int max) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("media-collect-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
