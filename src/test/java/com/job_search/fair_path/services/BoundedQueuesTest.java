package com.job_search.fair_path.services;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.job_search.fair_path.support.AnalysisTestSupport;
import com.zaxxer.hikari.HikariDataSource;

/**
 * A full pool queue fails the committed row with AI_BUSY, for both features. The write runs on
 * busyWriteExecutor, so the tests wait for it. The real pools are
 * saturated with latches (8 threads, 16 queued by default): nothing waits, and no AI call is made.
 */
class BoundedQueuesTest extends AnalysisTestSupport {

    @Autowired @Qualifier("analysisExecutor") ThreadPoolTaskExecutor analysisExecutor;
    @Autowired @Qualifier("comparisonExecutor") ThreadPoolTaskExecutor comparisonExecutor;
    @Autowired @Qualifier("maintenanceScheduler") ThreadPoolTaskScheduler maintenanceScheduler;
    @Autowired @Qualifier("busyWriteExecutor") ThreadPoolTaskExecutor busyWriteExecutor;
    @Autowired StaleWorkSweeper sweeper;
    @Autowired AiPools pools;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger queuedRan = new AtomicInteger();

    @AfterEach
    void releasePools() {
        // Runs even when an assertion failed: free the threads, then wait until the executors are idle so the
        // next test class sharing this context never starts behind this one's blocked or queued work.
        release.countDown();
        for (var pool : List.of(analysisExecutor, comparisonExecutor, busyWriteExecutor)) {
            await().atMost(Duration.ofSeconds(10))
                    .until(() -> pool.getActiveCount() == 0 && pool.getQueueSize() == 0);
        }
    }

    /** Every thread blocked and the whole queue filled, so the next submission is rejected. */
    private int saturate(ThreadPoolTaskExecutor pool, Consumer<Runnable> submit) throws Exception {
        int threads = pool.getCorePoolSize();
        int capacity = pool.getQueueCapacity();
        var started = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            submit.accept(() -> {
                started.countDown();
                waitForRelease();
            });
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < capacity; i++) {
            submit.accept(queuedRan::incrementAndGet);
        }
        assertThat(pool.getQueueSize()).isEqualTo(capacity);
        return capacity;
    }

    private void waitForRelease() {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void awaitQueuedWorkRan(int expected) {
        release.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> queuedRan.get() == expected);
    }

    private void awaitAnalysisFailed() {
        await().atMost(Duration.ofSeconds(5)).until(() -> "FAILED".equals(jdbc.queryForObject(
                "SELECT status FROM analysis WHERE user_id = ?", String.class, user.getId())));
    }

    private void saveJob() throws Exception {
        mockMvc.perform(post("/saved-jobs/prepare").header("Authorization", bearerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"jobId\":\"job\",\"title\":\"Engineer\",\"jobDescription\":\"Java and Go\"}"))
                .andExpect(status().isOk());
    }

    private Map<String, Object> jobRow() {
        return jdbc.queryForMap("SELECT comparison_status, comparison_error_code, comparison_retryable,"
                + " comparison_lease_token FROM saved_jobs WHERE job_id = 'job'");
    }

    @Test
    void aFullAnalysisQueueFailsTheRowWithAiBusyAndTheQueuedWorkStillRuns() throws Exception {
        int queued = saturate(analysisExecutor, analysisExecutor::execute);

        // The request itself still returns normally: the listener must not throw after commit.
        mockMvc.perform(post("/resumes/analyze").header("Authorization", bearerToken))
                .andExpect(status().isAccepted());

        awaitAnalysisFailed();
        mockMvc.perform(get("/resumes/analysis").header("Authorization", bearerToken))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.error_code").value("AI_BUSY"))
                .andExpect(jsonPath("$.retryable").value(true));
        assertThat(AiErrorCodes.isRetryable("AI_BUSY")).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM usage_record", Integer.class)).isZero();
        aiService.verify(0, anyRequestedFor(anyUrl()));

        awaitQueuedWorkRan(queued);
    }

    /** The busy write must not need a second connection while the request still holds the only free one. */
    @Test
    void aFullQueueStillMarksTheRowBusyWhenOnlyOneDatabaseConnectionIsFree() throws Exception {
        int queued = saturate(analysisExecutor, analysisExecutor::execute);
        var hikari = dataSource.unwrap(HikariDataSource.class);
        long originalTimeout = hikari.getConnectionTimeout();
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 1; i < hikari.getMaximumPoolSize(); i++) {
                held.add(hikari.getConnection());
            }
            hikari.setConnectionTimeout(1000);

            mockMvc.perform(post("/resumes/analyze").header("Authorization", bearerToken))
                    .andExpect(status().isAccepted());

            awaitAnalysisFailed();
            assertThat(jdbc.queryForObject("SELECT error_code FROM analysis WHERE user_id = ?", String.class,
                    user.getId())).isEqualTo("AI_BUSY");
        } finally {
            hikari.setConnectionTimeout(originalTimeout);
            for (Connection connection : held) {
                connection.close();
            }
        }

        awaitQueuedWorkRan(queued);
    }

    @Test
    void aFullComparisonQueueFailsTheRowWithAiBusyAndTheQueuedWorkStillRuns() throws Exception {
        int queued = saturate(comparisonExecutor, comparisonExecutor::execute);
        doCallRealMethod().when(comparisonWorker).onComparisonRequested(any());
        saveJob();

        mockMvc.perform(post("/saved-jobs/compare").header("Authorization", bearerToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"jobId\":\"job\"}"))
                .andExpect(status().isAccepted());

        await().atMost(Duration.ofSeconds(5)).until(() -> "FAILED".equals(jobRow().get("comparison_status")));
        assertThat(jobRow())
                .containsEntry("comparison_error_code", "AI_BUSY").containsEntry("comparison_retryable", true)
                .containsEntry("comparison_lease_token", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM usage_record", Integer.class)).isZero();
        aiService.verify(0, anyRequestedFor(anyUrl()));

        awaitQueuedWorkRan(queued);
    }

    @Test
    void theSweepStillRunsOnItsOwnSchedulerWhileBothPoolsAreSaturated() throws Exception {
        saturate(analysisExecutor, analysisExecutor::execute);
        saturate(comparisonExecutor, comparisonExecutor::execute);
        UUID analysis = UUID.randomUUID();
        jdbc.update("INSERT INTO analysis (id, user_id, resume_id, status, created_at) VALUES (?, ?, ?, 'PENDING', ?)",
                analysis, user.getId(), resume.getId(), Timestamp.from(clock.instant()));
        UUID job = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO saved_jobs (id, user_id, job_id, resume_id, comparison_status, updated_at)
                VALUES (?, ?, 'job', ?, 'PENDING', ?)
                """, job, user.getId(), resume.getId(), Timestamp.from(clock.instant().minus(Duration.ofMinutes(11))));

        clock.advance(Duration.ofMinutes(11));
        maintenanceScheduler.submit(sweeper::sweep).get(5, TimeUnit.SECONDS);

        assertThat(jdbc.queryForObject("SELECT error_code FROM analysis WHERE id = ?", String.class, analysis))
                .isEqualTo("ANALYSIS_TIMED_OUT");
        assertThat(jdbc.queryForObject("SELECT comparison_error_code FROM saved_jobs WHERE id = ?", String.class, job))
                .isEqualTo("COMPARISON_TIMED_OUT");
    }

    @Test
    void stuckBusyWritesDoNotDelayTheSweep() throws Exception {
        saturate(analysisExecutor, analysisExecutor::execute);
        int writes = maintenanceScheduler.getScheduledThreadPoolExecutor().getCorePoolSize();
        var writing = new CountDownLatch(1);
        var written = new CountDownLatch(writes);
        try {
            // Each rejection's write hangs, as if waiting for a connection or a row lock.
            for (int i = 0; i < writes; i++) {
                pools.submitAnalysis(UUID.randomUUID(), () -> { }, () -> {
                    writing.countDown();
                    waitForRelease();
                    written.countDown();
                    return true;
                });
            }
            assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();

            maintenanceScheduler.submit(sweeper::sweep).get(5, TimeUnit.SECONDS);

            assertThat(written.getCount()).isEqualTo(writes);
        } finally {
            release.countDown();
            assertThat(written.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aFullBusyWriteQueueDoesNotThrowToTheCaller() throws Exception {
        saturate(analysisExecutor, analysisExecutor::execute);
        // One write running and a full queue behind it, so the next one is rejected.
        int accepted = busyWriteExecutor.getMaxPoolSize() + busyWriteExecutor.getQueueCapacity();
        var writes = new AtomicInteger();
        BooleanSupplier stuck = () -> {
            waitForRelease();
            writes.incrementAndGet();
            return true;
        };
        for (int i = 0; i < accepted; i++) {
            pools.submitAnalysis(UUID.randomUUID(), () -> { }, stuck);
        }

        assertThatCode(() -> pools.submitAnalysis(UUID.randomUUID(), () -> { }, stuck)).doesNotThrowAnyException();

        release.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> writes.get() == accepted);
    }
}
