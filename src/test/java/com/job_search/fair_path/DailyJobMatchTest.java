package com.job_search.fair_path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.job_search.fair_path.entity.User;
import com.job_search.fair_path.repository.UserRepository;
import com.job_search.fair_path.services.DailyJobMatchService;
import com.job_search.fair_path.services.EmailService;
import com.job_search.fair_path.support.IntegrationTestBase;
import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

class DailyJobMatchTest extends IntegrationTestBase {
    @Autowired DailyJobMatchService service;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean EmailService mail;

    @Test
    void optingInAndTogglingAgainOnTheSameDayQueuesOneWelcome() throws Exception {
        at("2026-11-28T12:00:00Z");
        var user = user("welcome");
        assertThat(service.isEnabled(user.getId())).isFalse();

        service.setEnabled(user.getId(), true);
        service.setEnabled(user.getId(), true);
        assertThat(status(user, "IMMEDIATE")).isEqualTo("PENDING");
        service.poll();

        service.setEnabled(user.getId(), false);
        service.setEnabled(user.getId(), true);
        service.poll();

        assertThat(service.isEnabled(user.getId())).isTrue();
        assertThat(status(user, "IMMEDIATE")).isEqualTo("SENT");
        verify(mail, times(1)).sendDailyJobMatch(eq(user.getEmail()), anyString(), anyString());
    }

    @Test
    void optingOutCancelsPendingWelcomeAndSuppressesTheScheduledEmail() {
        at("2026-11-28T12:00:00Z");
        var user = user("opt-out");
        service.setEnabled(user.getId(), true);
        service.setEnabled(user.getId(), false);

        at("2026-11-28T14:30:00Z");
        service.poll();

        assertThat(status(user, "IMMEDIATE")).isEqualTo("CANCELED");
        assertThat(deliveries(user.getId(), "SCHEDULED")).isZero();
        verifyNoInteractions(mail);
    }

    @Test
    void scheduledCatchUpExcludesUsersWhoEnabledAfterNineEastern() {
        at("2026-11-28T12:00:00Z");
        var early = user("early");
        var late = user("late");
        service.setEnabled(early.getId(), true);
        service.poll();

        at("2026-11-28T14:30:00Z");
        service.setEnabled(late.getId(), true);
        service.poll();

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
                .when(mail).sendDailyJobMatch(eq(temporary.getEmail()), anyString(), anyString());
        doThrow(authFailure("535 Credentials rejected"))
                .when(mail).sendDailyJobMatch(eq(permanent.getEmail()), anyString(), anyString());

        service.setEnabled(temporary.getId(), true);
        service.setEnabled(permanent.getId(), true);
        service.poll();
        assertThat(status(temporary, "IMMEDIATE")).isEqualTo("PENDING");
        assertThat(status(permanent, "IMMEDIATE")).isEqualTo("FAILED");

        at("2026-11-28T12:16:00Z");
        service.poll();
        assertThat(status(temporary, "IMMEDIATE")).isEqualTo("SENT");
        verify(mail, times(2)).sendDailyJobMatch(eq(temporary.getEmail()), anyString(), anyString());
        verify(mail).sendDailyJobMatch(eq(permanent.getEmail()), anyString(), anyString());
    }

    @Test
    void expiredRowsFailAndScheduledCatchUpStopsAtTenEastern() {
        at("2026-11-28T12:00:00Z");
        var user = user("expired");
        service.setEnabled(user.getId(), true);

        at("2026-11-28T15:01:00Z");
        service.poll();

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
        service.poll();
        clearInvocations(mail);

        var firstScheduled = jdbc.queryForObject("""
                SELECT email FROM users WHERE daily_job_match_enabled ORDER BY id LIMIT 1
                """, String.class);
        var otherScheduled = firstScheduled.equals(first.getEmail()) ? second.getEmail() : first.getEmail();
        doAnswer(call -> {
            service.setEnabled(welcome.getId(), true);
            return null;
        }).when(mail).sendDailyJobMatch(eq(firstScheduled), anyString(), anyString());

        at("2026-11-28T14:15:00Z");
        service.poll();

        var order = inOrder(mail);
        order.verify(mail).sendDailyJobMatch(eq(firstScheduled), anyString(), anyString());
        order.verify(mail).sendDailyJobMatch(eq(welcome.getEmail()), anyString(), anyString());
        order.verify(mail).sendDailyJobMatch(eq(otherScheduled), anyString(), anyString());
        order.verifyNoMoreInteractions();
    }

    private void at(String instant) {
        clock.advance(Duration.between(clock.instant(), Instant.parse(instant)));
    }

    private User user(String name) {
        var user = new User("Test", "User", name, name + "@example.invalid", "unused");
        user.setEnabled(true);
        return users.saveAndFlush(user);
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
