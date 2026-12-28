package com.job_search.fair_path.services;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.job_search.fair_path.config.AiServiceProperties;

/**
 * Runs every SweepTarget, each in its own transaction, so one failing target
 * neither stops nor rolls back the others. Idempotent, threshold-based and
 * clocked by the injected Clock (comparisons by the database clock).
 * Logs the target name and count only, never rows.
 *
 * Refuses to be built when a target's processing threshold does not outlast the
 * slowest legitimate AI call, so a running call is never swept, or when its
 * pending threshold does not outlast the time to drain a full pool queue, so
 * a request that is only waiting its turn is never swept.
 */
@Component
public class StaleWorkSweeper {
    private static final Logger log = LoggerFactory.getLogger(StaleWorkSweeper.class);

    private final List<SweepTarget> targets;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public StaleWorkSweeper(List<SweepTarget> targets, PlatformTransactionManager transactions, Clock clock,
            AiServiceProperties ai) {
        this.targets = List.copyOf(targets);
        this.transaction = new TransactionTemplate(transactions);
        this.clock = clock;
        for (SweepTarget target : this.targets) {
            requirePositivePending(target);
            requireOutlastsSlowestRequest(target, ai);   // a running call is never swept
            requireOutlastsFullQueue(target, ai);        // a request waiting its turn is never swept
        }
    }

    /**
     * The original call, the one retry (the same count AiRequestExecution.call makes) and the wait
     * between. read-timeout limits each whole call (AiServiceClientConfiguration), so this is a real maximum.
     */
    static Duration slowestRequest(AiServiceProperties ai) {
        return ai.readTimeout().multipliedBy(AiRequestExecution.CALLS_PER_REQUEST).plus(ai.retryDelay());
    }

    /** The last queued request waits ceil(queue / threads) rounds of the slowest request. */
    static Duration fullQueueWait(SweepTarget target, Duration slowestRequest) {
        return slowestRequest.multipliedBy(rounds(target));
    }

    private static int rounds(SweepTarget target) {
        return (target.poolQueueCapacity() + target.poolThreads() - 1) / target.poolThreads();
    }

    private static void requirePositivePending(SweepTarget target) {
        if (target.pendingStaleAfter().isZero() || target.pendingStaleAfter().isNegative()) {
            throw new IllegalStateException(target.name() + " pending-stale-after is "
                    + seconds(target.pendingStaleAfter()) + "; it must be positive.");
        }
    }

    private static void requireOutlastsSlowestRequest(SweepTarget target, AiServiceProperties ai) {
        Duration slowest = slowestRequest(ai);
        if (target.processingStaleAfter().compareTo(slowest) <= 0) {
            throw new IllegalStateException(target.name() + " processing-stale-after is "
                    + seconds(target.processingStaleAfter()) + "; it must exceed "
                    + AiRequestExecution.CALLS_PER_REQUEST + " × read-timeout + retry-delay = "
                    + AiRequestExecution.CALLS_PER_REQUEST + " × " + seconds(ai.readTimeout()) + " + "
                    + seconds(ai.retryDelay()) + " = " + seconds(slowest)
                    + ". Raise processing-stale-after or lower read-timeout.");
        }
    }

    private static void requireOutlastsFullQueue(SweepTarget target, AiServiceProperties ai) {
        Duration slowest = slowestRequest(ai);
        Duration wait = fullQueueWait(target, slowest);
        if (target.pendingStaleAfter().compareTo(wait) <= 0) {
            throw new IllegalStateException(target.name() + " pending-stale-after is "
                    + seconds(target.pendingStaleAfter()) + "; a full queue can wait ceil("
                    + target.poolQueueCapacity() + " / " + target.poolThreads() + ") = " + rounds(target)
                    + " rounds × " + seconds(slowest) + " = " + seconds(wait)
                    + ". Raise pending-stale-after, or add threads, or shrink the queue.");
        }
    }

    /** "245 s", or "0.02 s" for sub-second test durations. */
    private static String seconds(Duration duration) {
        long millis = duration.toMillis();
        return (millis % 1000 == 0 ? String.valueOf(millis / 1000) : String.valueOf(millis / 1000.0)) + " s";
    }

    public void sweep() {
        var now = clock.instant();
        for (SweepTarget target : targets) {
            try {
                Integer swept = transaction.execute(status -> target.sweep(now));
                if (swept != null && swept > 0) {
                    log.warn("Sweep timed out stale work target={} count={}", target.name(), swept);
                }
            } catch (RuntimeException failure) {
                // Class name only: exception messages can carry row data.
                log.error("Sweep failed target={} error_type={}", target.name(), failure.getClass().getSimpleName());
            }
        }
    }
}
