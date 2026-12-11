package com.job_search.fair_path.services;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job_search.fair_path.entity.Resume;
import com.job_search.fair_path.repository.ResumeRepository;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DailyJobMatchService {
    private static final Logger log = LoggerFactory.getLogger(DailyJobMatchService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final EmailService email;
    private final ResumeRepository resumes;
    private final DailyMatchInventory inventory;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String settingsUrl;
    private final ZoneId zone;
    private final Duration deliveryWindow;
    private final Duration retryDelay;
    private final int maxRetries;
    private final int batchSize;

    public DailyJobMatchService(JdbcTemplate jdbc, TransactionTemplate transactions, EmailService email,
            ResumeRepository resumes, DailyMatchInventory inventory, ObjectMapper mapper,
            Clock clock, @Value("${fairpath.daily-job-match.settings-url}") String settingsUrl,
            @Value("${fairpath.daily-job-match.zone}") String zone,
            @Value("${fairpath.daily-job-match.delivery-window}") Duration deliveryWindow,
            @Value("${fairpath.daily-job-match.retry-delay}") Duration retryDelay,
            @Value("${fairpath.daily-job-match.max-retries}") int maxRetries,
            @Value("${fairpath.daily-job-match.batch-size}") int batchSize) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.email = email;
        this.resumes = resumes;
        this.inventory = inventory;
        this.mapper = mapper;
        this.clock = clock;
        this.settingsUrl = settingsUrl;
        this.zone = ZoneId.of(zone);
        this.deliveryWindow = deliveryWindow;
        this.retryDelay = retryDelay;
        this.maxRetries = maxRetries;
        this.batchSize = batchSize;
    }

    public boolean isEnabled(UUID userId) {
        return preference(userId, false);
    }

    public Optional<DailyMatchCriteria> criteria(UUID userId) {
        return jdbc.query("""
                SELECT salary, location, radius_miles FROM daily_job_match_criteria
                WHERE user_id = ? AND (salary <> '' OR btrim(location) <> '')
                """, (rs, row) -> new DailyMatchCriteria(rs.getString(1), rs.getString(2),
                rs.getObject(3, Integer.class)), userId).stream().findFirst();
    }

    public DailyMatchCriteria saveCriteria(UUID userId, DailyMatchCriteria input) {
        var criteria = input.validated();
        try {
            inventory.validateLocation(criteria.location());
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not validate the location");
        }
        transactions.executeWithoutResult(tx -> {
            preference(userId, true);
            jdbc.update("""
                    INSERT INTO daily_job_match_criteria (user_id, salary, location, radius_miles)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (user_id) DO UPDATE SET salary = EXCLUDED.salary,
                        location = EXCLUDED.location, radius_miles = EXCLUDED.radius_miles
                    """, userId, criteria.salary(), criteria.location(), criteria.radiusMiles());
        });
        return criteria;
    }

    private Optional<Resume> activeResume(UUID userId) {
        return resumes.findByUserId(userId).filter(resume -> resume.getStatus() == Resume.Status.ACTIVE);
    }

    @Transactional
    public boolean setEnabled(UUID userId, boolean enabled) {
        if (preference(userId, true) == enabled) return enabled;

        if (enabled && criteria(userId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Save match criteria before subscribing");
        }
        if (enabled && activeResume(userId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Upload a résumé before subscribing");
        }

        Instant now = clock.instant();
        jdbc.update("""
                UPDATE users SET daily_job_match_enabled = ?, daily_job_match_enabled_at = ?
                WHERE id = ?
                """, enabled, enabled ? Timestamp.from(now) : null, userId);
        if (enabled) {
            jdbc.update("""
                    INSERT INTO daily_job_match_delivery (user_id, delivery_date, kind, available_at, expires_at)
                    VALUES (?, ?, 'IMMEDIATE', ?, ?)
                    ON CONFLICT (user_id, delivery_date, kind) DO NOTHING
                    """, userId, now.atZone(zone).toLocalDate(), Timestamp.from(now),
                    Timestamp.from(now.plus(deliveryWindow)));
        } else {
            jdbc.update("""
                    UPDATE daily_job_match_delivery SET status = 'CANCELED'
                    WHERE user_id = ? AND status = 'PENDING'
                    """, userId);
        }
        return enabled;
    }

    private boolean preference(UUID userId, boolean lock) {
        String sql = """
                SELECT daily_job_match_enabled FROM users WHERE id = ? AND enabled
                """;
        return jdbc.query(sql + (lock ? " FOR UPDATE" : ""), (rs, row) -> rs.getBoolean(1), userId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    public void expirePendingDeliveries() {
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE daily_job_match_delivery SET status = 'FAILED'
                WHERE status = 'PENDING' AND (expires_at <= ? OR (kind = 'SCHEDULED' AND delivery_date < ?))
                """, Timestamp.from(now), now.atZone(zone).toLocalDate());
    }

    public void deliverPending() {
        for (int processed = 0; processed < batchSize; processed++) {
            var next = nextDelivery(clock.instant());
            if (next.isEmpty()) return;

            var delivery = next.get();
            var attempt = claim(delivery);
            attempt.ifPresent(claimed -> prepareAndDeliver(delivery, claimed));
        }
    }

    private Optional<DeliveryKey> nextDelivery(Instant now) {
        return jdbc.query("""
                SELECT d.user_id, d.delivery_date, d.kind
                FROM daily_job_match_delivery d JOIN users u ON u.id = d.user_id
                WHERE d.status = 'PENDING' AND d.available_at <= ? AND d.expires_at > ?
                    AND (d.kind = 'IMMEDIATE' OR d.delivery_date = ?)
                    AND u.enabled AND u.daily_job_match_enabled
                    AND EXISTS (SELECT 1 FROM resume r WHERE r.user_id = u.id AND r.status = 'ACTIVE')
                    AND EXISTS (
                        SELECT 1 FROM daily_job_match_criteria c
                        WHERE c.user_id = u.id AND (c.salary <> '' OR btrim(c.location) <> '')
                    )
                ORDER BY (d.kind = 'IMMEDIATE' AND d.attempts = 0) DESC,
                    d.available_at, d.user_id, d.delivery_date, d.kind
                LIMIT 1
                """, (rs, row) -> new DeliveryKey(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                rs.getString(3)), Timestamp.from(now), Timestamp.from(now), now.atZone(zone).toLocalDate()).stream().findFirst();
    }

    private Optional<Attempt> claim(DeliveryKey key) {
        Instant now = clock.instant();
        // Commit the attempt before calling SMTP. An interrupted attempt stays terminal.
        return jdbc.query("""
                UPDATE daily_job_match_delivery d SET status = 'FAILED', attempts = d.attempts + 1
                FROM users u
                WHERE d.user_id = ? AND d.delivery_date = ? AND d.kind = ? AND d.status = 'PENDING'
                    AND d.available_at <= ? AND d.expires_at > ?
                    AND (d.kind = 'IMMEDIATE' OR d.delivery_date = ?)
                    AND u.id = d.user_id AND u.enabled AND u.daily_job_match_enabled
                RETURNING d.attempts, d.expires_at, u.daily_job_match_enabled_at, d.message_payload::text, d.catalog_key
                """, (rs, row) -> new Attempt(rs.getInt(1), rs.getTimestamp(2).toInstant(),
                rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5)), key.userId(), key.date(), key.kind(),
                Timestamp.from(now), Timestamp.from(now), now.atZone(zone).toLocalDate()).stream().findFirst();
    }

    private void prepareAndDeliver(DeliveryKey key, Attempt attempt) {
        try {
            var message = attempt.payload() == null ? prepareWithRetry(key, attempt) :
                    Optional.of(mapper.readValue(attempt.payload(), Message.class));
            if (message.isEmpty()) return;
            var payload = message.get();
            if (attempt.payload() == null) {
                jdbc.update("""
                        UPDATE daily_job_match_delivery SET message_payload = CAST(? AS jsonb)
                        WHERE user_id = ? AND delivery_date = ? AND kind = ? AND status = 'FAILED' AND attempts = ?
                        """, mapper.writeValueAsString(payload), key.userId(), key.date(), key.kind(), attempt.count());
            }
            beginHandoff(key, attempt).ifPresent(smtpAttempts ->
                    transactions.executeWithoutResult(tx -> deliver(key, attempt, payload, smtpAttempts)));
        } catch (Exception failure) {
            log.warn("Daily Job Match {} run failed ({})", key.kind(), failure.getClass().getSimpleName());
        }
    }

    private Optional<Message> prepareWithRetry(DeliveryKey key, Attempt attempt) {
        try {
            return prepare(key, attempt);
        } catch (RuntimeException failure) {
            if (AiServiceErrors.isRetryablePreparationFailure(failure)
                    || failure instanceof ResourceAccessException
                    || failure instanceof RestClientResponseException http
                        && (http.getStatusCode().is5xxServerError() || http.getStatusCode().value() == 429)) {
                requeuePreparation(key, attempt);
            }
            throw failure;
        }
    }

    private void requeuePreparation(DeliveryKey key, Attempt attempt) {
        Instant retryAt = clock.instant().plus(retryDelay);
        if (attempt.count() > maxRetries || !retryAt.isBefore(attempt.expiresAt())) return;
        transactions.executeWithoutResult(tx -> {
            var active = jdbc.query("""
                    SELECT daily_job_match_enabled_at FROM users WHERE id = ? AND enabled AND daily_job_match_enabled
                    FOR UPDATE
                    """, (rs, row) -> rs.getTimestamp(1).toInstant(), key.userId());
            if (active.contains(attempt.enabledAt())) finish(key, attempt, "PENDING", retryAt, attempt.expiresAt());
        });
    }

    private Optional<Message> prepare(DeliveryKey key, Attempt attempt) {
        var criteria = criteria(key.userId());
        if (criteria.isEmpty()) return Optional.empty();
        var saved = criteria.get();
        if (key.kind().equals("IMMEDIATE")) return Optional.of(new Message(saved, null));
        var resume = activeResume(key.userId());
        if (resume.isEmpty()) return Optional.empty();
        var matches = inventory.rank(key.userId(), resume.get().getS3Key(), saved, attempt.catalogKey());
        if (matches.isEmpty()) requeuePreparation(key, attempt);
        if (matches.filter(List::isEmpty).isPresent() && !attempt.catalogKey().endsWith(":" + key.date())) {
            finish(key, attempt, "CANCELED", clock.instant(), attempt.expiresAt());
            return Optional.empty();
        }
        return matches.map(jobs -> new Message(null, jobs));
    }

    private Optional<Integer> beginHandoff(DeliveryKey key, Attempt attempt) {
        if (key.kind().equals("SCHEDULED") && !key.date().equals(clock.instant().atZone(zone).toLocalDate())) {
            return Optional.empty();
        }
        // Persist the handoff boundary so an uncertain send cannot be replaced after a crash.
        return jdbc.query("""
                UPDATE daily_job_match_delivery SET handoff_started = true, smtp_attempts = smtp_attempts + 1
                WHERE user_id = ? AND delivery_date = ? AND kind = ? AND status = 'FAILED' AND attempts = ?
                RETURNING smtp_attempts
                """, (rs, row) -> rs.getInt(1), key.userId(), key.date(), key.kind(), attempt.count())
                .stream().findFirst();
    }

    private void deliver(DeliveryKey key, Attempt attempt, Message message, int smtpAttempts) {
        // Hold the user lock through SMTP so opt-out and account deletion serialize with handoff.
        // A preference change or deletion for this user may wait for the mail connection timeouts.
        var recipient = jdbc.query("""
                SELECT email, first_name, username, daily_job_match_enabled_at
                FROM users WHERE id = ? AND enabled AND daily_job_match_enabled
                FOR UPDATE
                """, (rs, row) -> {
                    String name = rs.getString("first_name");
                    return new Recipient(rs.getString("email"),
                            name == null || name.isBlank() ? rs.getString("username") : name,
                            rs.getTimestamp("daily_job_match_enabled_at").toInstant());
                }, key.userId()).stream().findFirst();
        if (recipient.isEmpty() || !recipient.get().enabledAt().equals(attempt.enabledAt())) return;
        var user = recipient.get();

        if (activeResume(key.userId()).isEmpty()) return;
        Instant now = clock.instant();
        if (key.kind().equals("SCHEDULED") && !key.date().equals(now.atZone(zone).toLocalDate())) return;
        var outcome = EmailDelivery.attempt("Daily Job Match " + key.kind(), () -> {
            if (message.matches() == null) {
                email.sendDailyJobMatchConfirmation(user.address(), user.name(), settingsUrl, message.criteria());
            } else {
                email.sendDailyJobMatchDigest(user.address(), user.name(), settingsUrl, message.matches());
            }
        });
        if (outcome == EmailDelivery.Outcome.SENT) {
            if (message.matches() != null) {
                for (var match : message.matches()) {
                    jdbc.update("""
                            INSERT INTO daily_job_match_emailed_job (user_id, job_id) VALUES (?, ?)
                            ON CONFLICT (user_id, job_id) DO NOTHING
                            """, key.userId(), match.id());
                }
            }
            finish(key, attempt, "SENT", now, attempt.expiresAt());
        } else if (outcome == EmailDelivery.Outcome.RETRYABLE_FAILURE && smtpAttempts <= maxRetries) {
            Instant retryAt = clock.instant().plus(retryDelay);
            Instant expires = smtpAttempts == 1 ? now.plus(deliveryWindow) : attempt.expiresAt();
            if (retryAt.isBefore(expires)) finish(key, attempt, "PENDING", retryAt, expires);
        }
    }

    private void finish(DeliveryKey key, Attempt attempt, String status, Instant availableAt, Instant expiresAt) {
        if (status.equals("PENDING") && key.kind().equals("SCHEDULED")
                && !key.date().equals(availableAt.atZone(zone).toLocalDate())) return;
        jdbc.update("""
                UPDATE daily_job_match_delivery
                SET status = ?, available_at = ?, expires_at = ?
                WHERE user_id = ? AND delivery_date = ? AND kind = ? AND status = 'FAILED' AND attempts = ?
                  AND (? <> 'PENDING' OR NOT retry_blocked)
                """, status, Timestamp.from(availableAt), Timestamp.from(expiresAt),
                key.userId(), key.date(), key.kind(), attempt.count(), status);
    }

    private record DeliveryKey(UUID userId, LocalDate date, String kind) {}
    private record Recipient(String address, String name, Instant enabledAt) {}
    private record Attempt(int count, Instant expiresAt, Instant enabledAt, String payload, String catalogKey) {}
    private record Message(DailyMatchCriteria criteria, List<DailyMatchInventory.Match> matches) {}
}
