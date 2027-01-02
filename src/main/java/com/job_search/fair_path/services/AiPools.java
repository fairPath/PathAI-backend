package com.job_search.fair_path.services;

import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;

/**
 * The only way to start user-triggered AI work (rule 14). After commit, a feature's listener hands
 * its work here: it goes onto that feature's pool, or, when the pool's queue is full, {@code failBusy}
 * marks the row FAILED with AI_BUSY so the user's next poll sees it and can retry.
 *
 * The busy write runs on busyWriteExecutor, never on the caller's thread: the listener runs
 * after commit but before Spring releases the request's connection, so writing there would need a
 * second connection while holding the first, and could wait on itself when the datasource pool is full.
 * Nor on the maintenance scheduler: stuck writes would hold its threads and delay the scheduled jobs.
 */
@Component
public class AiPools {
    private static final Logger log = LoggerFactory.getLogger(AiPools.class);

    private final TaskExecutor analysisPool;
    private final TaskExecutor comparisonPool;
    private final TaskExecutor busyWriteExecutor;

    public AiPools(@Qualifier("analysisExecutor") TaskExecutor analysisPool,
            @Qualifier("comparisonExecutor") TaskExecutor comparisonPool,
            @Qualifier("busyWriteExecutor") TaskExecutor busyWriteExecutor) {
        this.analysisPool = analysisPool;
        this.comparisonPool = comparisonPool;
        this.busyWriteExecutor = busyWriteExecutor;
    }

    /** {@code failBusy} returns whether it failed the row (false: the row had already moved on). */
    public void submitAnalysis(UUID id, Runnable work, BooleanSupplier failBusy) {
        submit("analysis", analysisPool, id, work, failBusy);
    }

    /** {@code failBusy} returns whether it failed the row (false: the row had already moved on). */
    public void submitComparison(UUID id, Runnable work, BooleanSupplier failBusy) {
        submit("comparison", comparisonPool, id, work, failBusy);
    }

    private void submit(String feature, TaskExecutor pool, UUID id, Runnable work, BooleanSupplier failBusy) {
        try {
            pool.execute(work);
        } catch (TaskRejectedException full) {
            // Never throw from here: the caller runs after commit.
            log.warn("AI pool full, failing the row as busy feature={} correlation_id={}", feature, id);
            try {
                busyWriteExecutor.execute(() -> markBusy(feature, id, failBusy));
            } catch (TaskRejectedException rejected) {
                // Its queue is full or the app is shutting down; the sweep times the row out later.
                log.error("Could not hand off the busy write feature={} correlation_id={}", feature, id);
            }
        }
    }

    private void markBusy(String feature, UUID id, BooleanSupplier failBusy) {
        try {
            if (!failBusy.getAsBoolean()) {
                log.warn("Busy failure discarded, the row is no longer PENDING feature={} correlation_id={}",
                        feature, id);
            }
        } catch (RuntimeException error) {
            // e.g. the database is down; the sweep times the row out later.
            log.error("Could not mark the row busy feature={} correlation_id={} error_type={}", feature, id,
                    error.getClass().getSimpleName());
        }
    }
}
