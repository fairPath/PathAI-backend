package com.job_search.fair_path.services;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Component;

import com.job_search.fair_path.config.AiPoolProperties;
import com.job_search.fair_path.config.AnalysisProperties;
import com.job_search.fair_path.repository.AnalysisRepository;

/**
 * PENDING Analyses older than the pending threshold (from created_at) and PROCESSING ones older
 * than the processing threshold (from started_at). The SQL is AnalysisRepository.timeOutStale.
 */
@Component
public class AnalysisSweepTarget implements SweepTarget {
    private final AnalysisRepository analyses;
    private final AnalysisProperties limits;
    private final AiPoolProperties pools;

    public AnalysisSweepTarget(AnalysisRepository analyses, AnalysisProperties limits, AiPoolProperties pools) {
        this.analyses = analyses;
        this.limits = limits;
        this.pools = pools;
    }

    @Override public String name() { return "analysis"; }
    @Override public Duration pendingStaleAfter() { return limits.pendingStaleAfter(); }
    @Override public Duration processingStaleAfter() { return limits.processingStaleAfter(); }
    @Override public int poolThreads() { return pools.analysisThreads(); }
    @Override public int poolQueueCapacity() { return pools.analysisQueueCapacity(); }

    @Override
    public int sweep(Instant now) {
        return analyses.timeOutStale(AiErrorCodes.ANALYSIS_TIMED_OUT,
                now.minus(pendingStaleAfter()), now.minus(processingStaleAfter())).size();
    }
}
