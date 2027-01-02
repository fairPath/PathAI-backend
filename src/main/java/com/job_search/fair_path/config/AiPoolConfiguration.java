package com.job_search.fair_path.config;

import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * One bounded pool per user-triggered AI feature. A full queue rejects the submission (AbortPolicy,
 * surfaced as Spring's TaskRejectedException), and AiPools turns that into an AI_BUSY failure.
 * The sizes are validated by AiPoolProperties.
 *
 * The AI_BUSY write has its own small bounded executor, so a stuck write never holds a scheduler thread.
 */
@Configuration
@EnableConfigurationProperties(AiPoolProperties.class)
public class AiPoolConfiguration {
    private static final int BUSY_WRITE_THREADS = 1;
    private static final int BUSY_WRITE_QUEUE_CAPACITY = 100;

    @Bean("analysisExecutor")
    ThreadPoolTaskExecutor analysisExecutor(AiPoolProperties properties) {
        return executor(properties.analysisThreads(), properties.analysisQueueCapacity(), "analysis-");
    }

    @Bean("comparisonExecutor")
    ThreadPoolTaskExecutor comparisonExecutor(AiPoolProperties properties) {
        return executor(properties.comparisonThreads(), properties.comparisonQueueCapacity(), "comparison-");
    }

    @Bean("busyWriteExecutor")
    ThreadPoolTaskExecutor busyWriteExecutor() {
        return executor(BUSY_WRITE_THREADS, BUSY_WRITE_QUEUE_CAPACITY, "busy-write-");
    }

    private ThreadPoolTaskExecutor executor(int threads, int queueCapacity, String prefix) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(queueCapacity);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setThreadNamePrefix(prefix);
        return executor;
    }
}
