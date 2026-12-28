package com.job_search.fair_path.services;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

import com.job_search.fair_path.config.AiPoolProperties;
import com.job_search.fair_path.config.ComparisonProperties;

/**
 * PENDING comparisons whose lease expired (the lease is the processing threshold), and PENDING
 * ones with no lease older than the pending threshold, measured from the request: their
 * after-commit event was lost. The SQL is JobComparisonQueue.timeOutStale.
 */
@Component
public class ComparisonSweepTarget implements SweepTarget {
    private final JobComparisonQueue queue;
    private final ComparisonProperties limits;
    private final AiPoolProperties pools;

    public ComparisonSweepTarget(JobComparisonQueue queue, ComparisonProperties limits, AiPoolProperties pools) {
        this.queue = queue;
        this.limits = limits;
        this.pools = pools;
    }

    @Override public String name() { return "comparison"; }
    @Override public Duration pendingStaleAfter() { return limits.pendingStaleAfter(); }
    @Override public Duration processingStaleAfter() { return limits.processingStaleAfter(); }
    @Override public int poolThreads() { return pools.comparisonThreads(); }
    @Override public int poolQueueCapacity() { return pools.comparisonQueueCapacity(); }

    /** {@code now} is unused: comparison timestamps are written, and judged, by the database clock. */
    @Override
    public int sweep(Instant now) {
        return queue.timeOutStale(AiErrorCodes.COMPARISON_TIMED_OUT, pendingStaleAfter()).size();
    }
}
