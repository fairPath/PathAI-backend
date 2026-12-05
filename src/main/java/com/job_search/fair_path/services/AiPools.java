package com.job_search.fair_path.services;

import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The only way to start user-triggered AI work (rule 14). After commit, a feature's listener hands
 * its work here: it goes onto that feature's pool, or, when the pool's queue is full, {@code failBusy}
 * marks the row FAILED with AI_BUSY so the user's next poll sees it and can retry.
 *
 * The busy write runs in a new transaction: the listener runs after commit, while the committed
 * transaction is still bound to the thread, and a write joining it would never be saved.
 */
@Component
public class AiPools {
    private static final Logger log = LoggerFactory.getLogger(AiPools.class);

    private final TaskExecutor analysisPool;
    private final TaskExecutor comparisonPool;
    private final TransactionTemplate newTransaction;

    public AiPools(@Qualifier("analysisExecutor") TaskExecutor analysisPool,
            @Qualifier("comparisonExecutor") TaskExecutor comparisonPool, PlatformTransactionManager transactions) {
        this.analysisPool = analysisPool;
        this.comparisonPool = comparisonPool;
        this.newTransaction = new TransactionTemplate(transactions);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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
                Boolean failed = newTransaction.execute(status -> failBusy.getAsBoolean());
                if (!Boolean.TRUE.equals(failed)) {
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
}
