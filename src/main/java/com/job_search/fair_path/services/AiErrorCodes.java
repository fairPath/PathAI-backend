package com.job_search.fair_path.services;

/**
 * The error codes Spring writes itself, for every AI feature, and which stored codes a retry can
 * never fix. Anything not on the permanent list is retryable: a missing Retry button on a transient
 * failure blocks the user, while a Retry on a permanent one only costs a click.
 */
public final class AiErrorCodes {

    static final String INTERNAL_ERROR = "INTERNAL_ERROR";
    /** Written by Spring when a pool's queue is full. Retryable, so deliberately not on the permanent list. */
    public static final String AI_BUSY = "AI_BUSY";
    static final String ANALYSIS_TIMED_OUT = "ANALYSIS_TIMED_OUT";
    static final String COMPARISON_TIMED_OUT = "COMPARISON_TIMED_OUT";

    private AiErrorCodes() {
    }

    public static boolean isRetryable(String errorCode) {
        return AiServiceErrors.isRetryableAnalysisCode(errorCode);
    }
}
