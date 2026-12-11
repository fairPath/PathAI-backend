package com.job_search.fair_path.services;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class DailyMatchDeliveryQueue {
    private final JdbcTemplate jdbc;
    private final Duration deliveryWindow;

    DailyMatchDeliveryQueue(JdbcTemplate jdbc,
            @Value("${fairpath.daily-job-match.delivery-window}") Duration deliveryWindow) {
        this.jdbc = jdbc;
        this.deliveryWindow = deliveryWindow;
    }

    void cancelForRefresh(LocalDate date) {
        jdbc.update("""
                UPDATE daily_job_match_delivery
                SET status = CASE WHEN status = 'FAILED' AND handoff_started THEN status ELSE 'CANCELED' END,
                    retry_blocked = true
                WHERE kind = 'SCHEDULED'
                  AND ((delivery_date <= ? AND status = 'PENDING') OR (delivery_date = ? AND status = 'FAILED'))
                """, date, date);
    }

    public void enqueue(LocalDate date, String catalogKey, Instant now) {
        jdbc.update("""
                INSERT INTO daily_job_match_delivery
                    (user_id, delivery_date, kind, available_at, expires_at, catalog_key)
                SELECT u.id, ?, 'SCHEDULED', ?, ?, ? FROM users u
                WHERE u.enabled AND u.daily_job_match_enabled AND u.daily_job_match_enabled_at <= ?
                    AND EXISTS (SELECT 1 FROM resume r WHERE r.user_id = u.id AND r.status = 'ACTIVE')
                    AND EXISTS (
                        SELECT 1 FROM daily_job_match_criteria c
                        WHERE c.user_id = u.id AND (c.salary <> '' OR btrim(c.location) <> '')
                    )
                ON CONFLICT (user_id, delivery_date, kind) DO UPDATE
                    SET status = 'PENDING', available_at = EXCLUDED.available_at, expires_at = EXCLUDED.expires_at,
                        catalog_key = EXCLUDED.catalog_key, message_payload = NULL, retry_blocked = false
                    WHERE daily_job_match_delivery.status = 'CANCELED'
                      AND NOT daily_job_match_delivery.handoff_started
                """, date, Timestamp.from(now), Timestamp.from(now.plus(deliveryWindow)), catalogKey, Timestamp.from(now));
    }
}
