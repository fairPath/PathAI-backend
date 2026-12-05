package com.job_search.fair_path.config;

import com.job_search.fair_path.services.DailyJobMatchService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@ConditionalOnProperty(name = "fairpath.daily-job-match.scheduling-enabled", havingValue = "true")
public class DailyJobMatchConfiguration {
    private final DailyJobMatchService service;

    public DailyJobMatchConfiguration(DailyJobMatchService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${fairpath.daily-job-match.poll-interval}", scheduler = MaintenanceConfiguration.SCHEDULER)
    public void poll() {
        service.poll();
    }
}
