package com.job_search.fair_path.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The shared maintenance scheduler (fairpath.maintenance.*). The sweep's interval and on/off switch
 * are read by SweepConfiguration's @Scheduled and @ConditionalOnProperty directly.
 */
@ConfigurationProperties("fairpath.maintenance")
public record MaintenanceProperties(
        /** One thread per scheduled job: the sweep, account deletion and Daily Job Match. */
        @DefaultValue("3") int schedulerThreads) {
}
