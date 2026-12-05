package com.job_search.fair_path.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

import com.job_search.fair_path.services.StaleWorkSweeper;

/**
 * The sweep's schedule. Never disable it outside tests: nothing else recovers stuck work.
 * Tests turn it off (fairpath.maintenance.sweep-enabled=false) and call the sweep directly.
 */
@Configuration
@ConditionalOnProperty(name = "fairpath.maintenance.sweep-enabled", havingValue = "true", matchIfMissing = true)
public class SweepConfiguration {
    private final StaleWorkSweeper sweeper;

    public SweepConfiguration(StaleWorkSweeper sweeper) {
        this.sweeper = sweeper;
    }

    /** Once at startup (catches work stranded by a restart), then every sweep-interval. */
    @Scheduled(initialDelay = 0, fixedDelayString = "${fairpath.maintenance.sweep-interval:1m}",
            scheduler = MaintenanceConfiguration.SCHEDULER)
    public void poll() {
        sweeper.sweep();
    }
}
