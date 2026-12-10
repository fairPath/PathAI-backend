package com.job_search.fair_path.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.job_search.fair_path.services.DailyJobMatchService;
import com.job_search.fair_path.services.DailyMatchInventory;
import org.junit.jupiter.api.Test;

class DailyJobMatchConfigurationTest {
    @Test
    void pollsThroughTheWorkerPoolAndKeepsQueuedWorkWhenThePoolIsBusy() throws InterruptedException {
        var service = mock(DailyJobMatchService.class);
        var workers = DailyJobMatchConfiguration.dailyJobMatchExecutor(1);
        workers.initialize();
        var scheduler = new DailyJobMatchConfiguration(service, mock(DailyMatchInventory.class), workers);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            release.await();
            return null;
        }).when(service).deliverPending();

        try {
            scheduler.poll();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.poll();
            verify(service, times(2)).expirePendingDeliveries();
            verify(service).deliverPending();
            assertThat(workers.getThreadPoolExecutor().getQueue()).isEmpty();
        } finally {
            release.countDown();
            workers.destroy();
        }
    }
}
