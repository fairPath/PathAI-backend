package com.job_search.fair_path.config;

import com.job_search.fair_path.services.DailyJobMatchService;
import com.job_search.fair_path.services.DailyMatchInventory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@ConditionalOnProperty(name = "fairpath.daily-job-match.scheduling-enabled", havingValue = "true")
public class DailyJobMatchConfiguration {
    private final DailyJobMatchService service;
    private final DailyMatchInventory inventory;
    private final ThreadPoolTaskExecutor workers;

    public DailyJobMatchConfiguration(DailyJobMatchService service, DailyMatchInventory inventory,
            @Qualifier("dailyJobMatchExecutor") ThreadPoolTaskExecutor workers) {
        this.service = service;
        this.inventory = inventory;
        this.workers = workers;
    }

    // Move to maintenanceScheduler when fairPath-planning #59 introduces it.
    @Scheduled(fixedDelayString = "${fairpath.daily-job-match.poll-interval}", scheduler = "dailyJobMatchScheduler")
    public void poll() {
        service.expirePendingDeliveries();
        try {
            workers.execute(service::deliverPending);
        } catch (TaskRejectedException busy) {
            // Work stays in PostgreSQL for a later poll.
        }
    }

    @Scheduled(fixedDelayString = "${fairpath.daily-job-match.catalog-poll-interval}",
            scheduler = "dailyJobMatchCatalogScheduler")
    public void refreshCatalog() {
        inventory.refreshWhenDue();
    }

    @Bean
    ThreadPoolTaskScheduler dailyJobMatchCatalogScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("daily-job-match-catalog-");
        return scheduler;
    }

    @Bean
    static ThreadPoolTaskExecutor dailyJobMatchExecutor(
            @Value("${fairpath.daily-job-match.worker-threads}") int threads) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("daily-job-match-worker-");
        return executor;
    }

    @Bean
    ThreadPoolTaskScheduler dailyJobMatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("daily-job-match-");
        return scheduler;
    }
}
