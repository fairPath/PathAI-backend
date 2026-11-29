package com.job_search.fair_path.config;

import com.job_search.fair_path.services.DailyJobMatchService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnProperty(name = "fairpath.daily-job-match.scheduling-enabled", havingValue = "true")
public class DailyJobMatchConfiguration {
    private final DailyJobMatchService service;

    public DailyJobMatchConfiguration(DailyJobMatchService service) {
        this.service = service;
    }

    // Move to maintenanceScheduler when fairPath-planning #59 introduces it.
    @Scheduled(fixedDelayString = "${fairpath.daily-job-match.poll-interval}", scheduler = "dailyJobMatchScheduler")
    public void poll() {
        service.poll();
    }

    @Bean
    ThreadPoolTaskScheduler dailyJobMatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("daily-job-match-");
        return scheduler;
    }
}
