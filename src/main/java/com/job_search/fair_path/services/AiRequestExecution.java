package com.job_search.fair_path.services;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.job_search.fair_path.config.AiServiceProperties;

/**
 * One AI-service call with the one automatic retry, shared by every AI feature. Only an unreachable
 * service (a refused connection, or a 503 without our error envelope) is retried: the model never
 * ran, so a second try is safe. Work is started on a pool by AiPools, not here.
 */
@Component
public class AiRequestExecution {
    private static final Logger log = LoggerFactory.getLogger(AiRequestExecution.class);

    /** The original call plus the one automatic retry; the sweep's boot check uses the same count. */
    public static final int CALLS_PER_REQUEST = 2;

    private final AiServiceProperties properties;

    public AiRequestExecution(AiServiceProperties properties) {
        this.properties = properties;
    }

    public <T> T call(UUID correlationId, Supplier<T> request) {
        try {
            return request.get();
        } catch (RuntimeException first) {
            if (!AiServiceErrors.isUnreachable(first)) throw first;
            Duration delay = properties.retryDelay();
            log.warn("AI service unreachable, retrying once in {} correlation_id={}", delay, correlationId);
            waitOrGiveUp(delay, first);
            return request.get();
        }
    }

    /** Waits before the retry; an interrupt (e.g. shutdown) gives up with the first failure instead. */
    private static void waitOrGiveUp(Duration delay, RuntimeException first) {
        if (delay.isZero()) return;
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw first;
        }
    }
}
