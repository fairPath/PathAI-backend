package com.job_search.fair_path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.List;
import java.util.Optional;

import com.job_search.fair_path.entity.User;
import com.job_search.fair_path.entity.Resume;
import com.job_search.fair_path.repository.ResumeRepository;
import com.job_search.fair_path.services.DailyMatchCriteria;
import com.job_search.fair_path.services.DailyMatchInventory;
import com.job_search.fair_path.services.DailyMatchDeliveryQueue;
import com.job_search.fair_path.repository.UserRepository;
import com.job_search.fair_path.services.DailyJobMatchService;
import com.job_search.fair_path.services.EmailService;
import com.job_search.fair_path.support.IntegrationTestBase;
import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class DailyJobMatchTest extends IntegrationTestBase {
    private static final LocalDate CATALOG_DATE = LocalDate.parse("2026-11-28");
    private static final String CATALOG_KEY = "test-catalog:" + CATALOG_DATE;

    @Autowired DailyJobMatchService service;
    @Autowired DailyMatchDeliveryQueue queue;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean EmailService mail;
    @MockitoBean DailyMatchInventory inventory;
    @Autowired ResumeRepository resumes;

    @BeforeEach
    void noMatchingListings() {
        when(inventory.rank(any(), anyString(), any(), eq(CATALOG_KEY))).thenReturn(Optional.of(List.of()));
    }

    @Test
    void unresolvedLocationDoesNotReplaceSavedCriteria() {
        var subscriber = user("unresolved-location");
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        }).when(inventory).validateLocation("No such city");
        assertThatThrownBy(() -> service.saveCriteria(subscriber.getId(),
                new DailyMatchCriteria("", "No such city", 25)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThat(service.criteria(subscriber.getId()).orElseThrow().salary()).isEqualTo("$60k+");
    }

    @Test
    void retriesAnUnavailableCatalogBeforeItsDeliveryExpires() {
        at("2026-11-28T12:00:00Z");
        var subscriber = user("catalog-retry");
        service.setEnabled(subscriber.getId(), true);
        poll();

        when(inventory.rank(eq(subscriber.getId()), anyString(), any(), eq(CATALOG_KEY)))
                .thenReturn(Optional.empty()).thenReturn(Optional.of(List.of()));
        at("2026-11-28T14:05:00Z");
        queue.enqueue(CATALOG_DATE, CATALOG_KEY, clock.instant());
        poll();
        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("PENDING");

        at("2026-11-28T14:21:00Z");
        poll();
        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("SENT");
    }

    @Test
    void preparationRetriesDoNotConsumeSmtpRetries() throws Exception {
        at("2026-11-28T12:00:00Z");
        var subscriber = user("independent-retries");
        service.setEnabled(subscriber.getId(), true);
        poll();

        when(inventory.rank(eq(subscriber.getId()), anyString(), any(), eq(CATALOG_KEY)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.empty())
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(List.of()));
        doThrow(authFailure("454 Temporary authentication failure"))
                .when(mail).sendDailyJobMatchDigest(eq(subscriber.getEmail()), anyString(), anyString(), any());
        at("2026-11-28T14:05:00Z");
        queue.enqueue(CATALOG_DATE, CATALOG_KEY, clock.instant());

        for (int retry = 0; retry < 3; retry++) {
            poll();
            assertThat(status(subscriber, "SCHEDULED")).isEqualTo("PENDING");
            clock.advance(Duration.ofMinutes(15));
        }
        verify(mail, never()).sendDailyJobMatchDigest(anyString(), anyString(), anyString(), any());

        for (int retry = 0; retry < 3; retry++) {
            poll();
            assertThat(status(subscriber, "SCHEDULED")).isEqualTo("PENDING");
            clock.advance(Duration.ofMinutes(15));
        }
        poll();

        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("FAILED");
        assertThat(jdbc.queryForMap("""
                SELECT attempts, smtp_attempts FROM daily_job_match_delivery WHERE user_id = ? AND kind = 'SCHEDULED'
                """, subscriber.getId())).containsEntry("attempts", 7).containsEntry("smtp_attempts", 4);
        verify(inventory, times(4)).rank(eq(subscriber.getId()), anyString(), any(), eq(CATALOG_KEY));
        verify(mail, times(4)).sendDailyJobMatchDigest(eq(subscriber.getEmail()), anyString(), anyString(), any());
    }

    @Test
    void rejectsEmptyPreferencesAndRequiresSavedCriteriaToSubscribe() {
        var user = user("no-filters");
        jdbc.update("DELETE FROM daily_job_match_criteria WHERE user_id = ?", user.getId());

        assertThatThrownBy(() -> service.saveCriteria(user.getId(), new DailyMatchCriteria("", "", null)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.setEnabled(user.getId(), true))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(service.isEnabled(user.getId())).isFalse();
        assertThat(deliveries(user.getId(), "IMMEDIATE")).isZero();
    }

    @Test
    void subscriptionRequiresAnActiveResumeEvenWithSavedCriteria() {
        var user = user("missing-resume");
        resumes.delete(resumes.findByUserId(user.getId()).orElseThrow());

        assertThatThrownBy(() -> service.setEnabled(user.getId(), true))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThat(service.isEnabled(user.getId())).isFalse();
        assertThat(deliveries(user.getId(), "IMMEDIATE")).isZero();
    }

    @Test
    void optingInAndTogglingAgainOnTheSameDayQueuesOneWelcome() throws Exception {
        at("2026-11-28T12:00:00Z");
        var user = user("welcome");
        assertThat(service.isEnabled(user.getId())).isFalse();

        service.setEnabled(user.getId(), true);
        service.setEnabled(user.getId(), true);
        assertThat(status(user, "IMMEDIATE")).isEqualTo("PENDING");
        poll();

        service.setEnabled(user.getId(), false);
        service.setEnabled(user.getId(), true);
        poll();

        assertThat(service.isEnabled(user.getId())).isTrue();
        assertThat(status(user, "IMMEDIATE")).isEqualTo("SENT");
        verify(mail, times(1)).sendDailyJobMatchConfirmation(eq(user.getEmail()), anyString(), anyString(), any());
    }

    @Test
    void optingOutCancelsPendingWelcomeAndSuppressesTheScheduledEmail() {
        at("2026-11-28T12:00:00Z");
        var user = user("opt-out");
        service.setEnabled(user.getId(), true);
        service.setEnabled(user.getId(), false);

        at("2026-11-28T14:15:00Z");
        poll();

        assertThat(status(user, "IMMEDIATE")).isEqualTo("CANCELED");
        assertThat(deliveries(user.getId(), "SCHEDULED")).isZero();
        verifyNoInteractions(mail);
    }

    @Test
    void publicationQueuesOnlyUsersSubscribedAtPublication() {
        at("2026-11-28T12:00:00Z");
        var early = user("early");
        var late = user("late");
        service.setEnabled(early.getId(), true);
        poll();

        at("2026-11-28T14:15:00Z");
        queue.enqueue(CATALOG_DATE, CATALOG_KEY, clock.instant());
        service.setEnabled(late.getId(), true);
        poll();

        assertThat(status(early, "SCHEDULED")).isEqualTo("SENT");
        assertThat(status(late, "IMMEDIATE")).isEqualTo("SENT");
        assertThat(deliveries(late.getId(), "SCHEDULED")).isZero();
    }

    @Test
    void retriesConfirmedTemporaryFailuresAndLeavesPermanentFailuresTerminal() throws Exception {
        at("2026-11-28T12:00:00Z");
        var temporary = user("temporary");
        var permanent = user("permanent");
        doThrow(authFailure("454 Temporary authentication failure")).doNothing()
                .when(mail).sendDailyJobMatchConfirmation(eq(temporary.getEmail()), anyString(), anyString(), any());
        doThrow(authFailure("535 Credentials rejected"))
                .when(mail).sendDailyJobMatchConfirmation(eq(permanent.getEmail()), anyString(), anyString(), any());

        service.setEnabled(temporary.getId(), true);
        service.setEnabled(permanent.getId(), true);
        poll();
        assertThat(status(temporary, "IMMEDIATE")).isEqualTo("PENDING");
        assertThat(status(permanent, "IMMEDIATE")).isEqualTo("FAILED");

        at("2026-11-28T12:16:00Z");
        poll();
        assertThat(status(temporary, "IMMEDIATE")).isEqualTo("SENT");
        verify(mail, times(2)).sendDailyJobMatchConfirmation(eq(temporary.getEmail()), anyString(), anyString(), any());
        verify(mail).sendDailyJobMatchConfirmation(eq(permanent.getEmail()), anyString(), anyString(), any());
    }

    @Test
    void expiredRowsFailAndScheduledCatchUpStopsAtDeliveryCutoff() {
        at("2026-11-28T12:00:00Z");
        var user = user("expired");
        service.setEnabled(user.getId(), true);

        at("2026-11-28T15:01:00Z");
        poll();

        assertThat(status(user, "IMMEDIATE")).isEqualTo("FAILED");
        assertThat(deliveries(user.getId(), "SCHEDULED")).isZero();
        verifyNoInteractions(mail);
    }

    @Test
    void welcomeQueuedDuringAScheduledSendGoesBeforeTheRestOfTheBacklog() throws Exception {
        at("2026-11-28T12:00:00Z");
        var first = user("scheduled-first");
        var second = user("scheduled-second");
        var welcome = user("new-welcome");
        service.setEnabled(first.getId(), true);
        service.setEnabled(second.getId(), true);
        poll();
        clearInvocations(mail);

        var firstScheduled = jdbc.queryForObject("""
                SELECT email FROM users WHERE daily_job_match_enabled ORDER BY id LIMIT 1
                """, String.class);
        var otherScheduled = firstScheduled.equals(first.getEmail()) ? second.getEmail() : first.getEmail();
        doAnswer(call -> {
            service.setEnabled(welcome.getId(), true);
            return null;
        }).when(mail).sendDailyJobMatchDigest(eq(firstScheduled), anyString(), anyString(), any());

        at("2026-11-28T14:15:00Z");
        queue.enqueue(CATALOG_DATE, CATALOG_KEY, clock.instant());
        poll();

        var order = inOrder(mail);
        order.verify(mail).sendDailyJobMatchDigest(eq(firstScheduled), anyString(), anyString(), any());
        order.verify(mail).sendDailyJobMatchConfirmation(eq(welcome.getEmail()), anyString(), anyString(), any());
        order.verify(mail).sendDailyJobMatchDigest(eq(otherScheduled), anyString(), anyString(), any());
        order.verifyNoMoreInteractions();
    }

    @Test
    void midnightExpiresQueuedDigestEvenWhenItsRetryWindowIsStillOpen() throws Exception {
        at("2026-11-29T04:45:00Z");
        var subscriber = user("midnight");
        service.setEnabled(subscriber.getId(), true);
        poll();
        queue.enqueue(CATALOG_DATE, CATALOG_KEY, clock.instant());
        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("PENDING");

        at("2026-11-29T05:00:00Z");
        poll();

        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("FAILED");
        verify(mail, never()).sendDailyJobMatchDigest(anyString(), anyString(), anyString(), any());
    }

    @Test
    void fallbackWithNoMatchesSendsNoDigest() throws Exception {
        at("2026-11-28T14:00:00Z");
        var subscriber = user("empty-fallback");
        service.setEnabled(subscriber.getId(), true);
        poll();
        String fallback = "test-catalog:2026-11-27";
        when(inventory.rank(eq(subscriber.getId()), anyString(), any(), eq(fallback)))
                .thenReturn(Optional.of(List.of()));

        queue.enqueue(CATALOG_DATE, fallback, clock.instant());
        poll();

        assertThat(status(subscriber, "SCHEDULED")).isEqualTo("CANCELED");
        verify(mail, never()).sendDailyJobMatchDigest(anyString(), anyString(), anyString(), any());
    }

    private void poll() {
        service.expirePendingDeliveries();
        service.deliverPending();
    }

    private void at(String instant) {
        clock.advance(Duration.between(clock.instant(), Instant.parse(instant)));
    }

    private User user(String name) {
        var user = new User("Test", "User", name, name + "@example.invalid", "unused");
        user.setEnabled(true);
        var saved = users.saveAndFlush(user);
        var resume = new Resume();
        resume.setUserId(saved.getId());
        resume.setS3Bucket("test");
        resume.setS3Key("resumes/" + saved.getId() + "/active.pdf");
        resume.setFileName("active.pdf");
        resume.setStatus(Resume.Status.ACTIVE);
        resumes.saveAndFlush(resume);
        service.saveCriteria(saved.getId(), new DailyMatchCriteria("$60k+", "", null));
        return saved;
    }

    private String status(User user, String kind) {
        return jdbc.queryForObject("""
                SELECT status FROM daily_job_match_delivery WHERE user_id = ? AND kind = ?
                """, String.class, user.getId(), kind);
    }

    private int deliveries(UUID userId, String kind) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM daily_job_match_delivery WHERE user_id = ? AND kind = ?
                """, Integer.class, userId, kind);
    }

    private MailAuthenticationException authFailure(String reply) {
        return new MailAuthenticationException(new AuthenticationFailedException(reply));
    }
}
