package com.job_search.fair_path.services;

import com.job_search.fair_path.exceptions.ComparisonFailure;

import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job_search.fair_path.config.ComparisonProperties;

/** Claims commit before inference. Resolve the user's live resume on every attempt. */
@Repository
public class JobComparisonQueue {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    /** processing-stale-after is the lease length: a claimed row still PENDING after it is stuck. */
    private final ComparisonProperties limits;

    public record Task(UUID savedJobId, UUID requestId, UUID leaseToken, String jobId,
            String s3Key, String description, int attempt, UUID resumeId, Instant resumeUpdatedAt) {}

    public JobComparisonQueue(JdbcTemplate jdbc, ObjectMapper mapper, ComparisonProperties limits) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.limits = limits;
    }

    public Optional<Task> claim() { return claim(null); }

    public Optional<Task> claim(UUID requestId) {
        return jdbc.query("""
                UPDATE saved_jobs AS job SET
                    comparison_request_id = COALESCE(job.comparison_request_id, ?),
                    comparison_lease_token = ?,
                    comparison_lease_until = CURRENT_TIMESTAMP + INTERVAL '1 millisecond' * ?,
                    comparison_attempts = COALESCE(job.comparison_attempts, 0) + 1
                WHERE job.id = (
                    SELECT id FROM saved_jobs
                    WHERE comparison_status = 'PENDING'
                        AND EXISTS (SELECT 1 FROM users u WHERE u.id = saved_jobs.user_id AND u.enabled)
                        AND COALESCE(comparison_attempts, 0) = 0
                        AND (CAST(? AS uuid) IS NULL OR comparison_request_id = ?)
                        AND (comparison_next_attempt_at IS NULL OR comparison_next_attempt_at <= CURRENT_TIMESTAMP)
                        AND (comparison_lease_until IS NULL OR comparison_lease_until <= CURRENT_TIMESTAMP)
                    ORDER BY comparison_next_attempt_at NULLS FIRST, created_at
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                RETURNING job.id, job.comparison_request_id, job.comparison_lease_token, job.job_id,
                    (SELECT r.s3_key FROM resume r WHERE r.user_id = job.user_id AND r.status = 'ACTIVE') AS s3_key,
                    (SELECT r.id FROM resume r WHERE r.user_id = job.user_id AND r.status = 'ACTIVE') AS resume_id,
                    (SELECT r.updated_at FROM resume r WHERE r.user_id = job.user_id AND r.status = 'ACTIVE') AS resume_updated_at,
                    COALESCE(job.job_description, '') AS description, job.comparison_attempts
                """, (rs, row) -> {
                    Timestamp version = rs.getTimestamp("resume_updated_at");
                    return new Task(rs.getObject("id", UUID.class),
                        rs.getObject("comparison_request_id", UUID.class),
                        rs.getObject("comparison_lease_token", UUID.class), rs.getString("job_id"),
                        rs.getString("s3_key"), rs.getString("description"), rs.getInt("comparison_attempts"),
                        rs.getObject("resume_id", UUID.class), version == null ? null : version.toInstant());
                }, UUID.randomUUID(), UUID.randomUUID(), limits.processingStaleAfter().toMillis(), requestId, requestId).stream().findFirst();
    }

    public boolean complete(Task task, JobComparisonClient.Result result) throws JsonProcessingException {
        result.validate();
        return jdbc.update("""
                UPDATE saved_jobs AS job SET comparison_status = 'COMPLETED', match_score = ?,
                    skill_match_score = ?, experience_match_score = ?, resume_advice = ?,
                    matched_skills = CAST(? AS jsonb), missing_skills = CAST(? AS jsonb),
                    relevant_experience = ?, other_gaps = CAST(? AS jsonb),
                    resume_id = ?, comparison_resume_updated_at = ?, comparison_completed_at = CURRENT_TIMESTAMP,
                    comparison_error_code = NULL, comparison_retryable = NULL,
                    comparison_lease_token = NULL, comparison_lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE job.id = ? AND comparison_request_id = ? AND comparison_lease_token = ?
                    AND comparison_status = 'PENDING' AND comparison_lease_until > CURRENT_TIMESTAMP
                    AND EXISTS (SELECT 1 FROM users u WHERE u.id = job.user_id AND u.enabled FOR SHARE)
                    AND EXISTS (SELECT 1 FROM resume r WHERE r.user_id = job.user_id
                        AND r.id = ? AND r.updated_at = ? AND r.status = 'ACTIVE' AND r.s3_key = ?)
                """, result.matchScore(), result.skillMatchScore(), result.experienceMatchScore(), result.resumeAdvice(),
                mapper.writeValueAsString(result.matchedSkills()),
                mapper.writeValueAsString(result.missingSkills()), result.relevantExperience(),
                mapper.writeValueAsString(result.otherGaps()), task.resumeId(), Timestamp.from(task.resumeUpdatedAt()),
                task.savedJobId(), task.requestId(), task.leaseToken(), task.resumeId(),
                Timestamp.from(task.resumeUpdatedAt()), task.s3Key()) == 1;
    }

    /**
     * Fails a row that was requested but never claimed (the pool's queue was full): guarded to PENDING
     * with no lease, scoped to the request id, so a claimed or already-finished row is left alone.
     * AiPools calls it on the maintenance scheduler, never on the request's thread.
     */
    public boolean failPending(UUID requestId, ComparisonFailure failure) {
        return jdbc.update("""
                UPDATE saved_jobs SET comparison_status = 'FAILED',
                    comparison_error_code = ?, comparison_retryable = ?,
                    comparison_next_attempt_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE comparison_request_id = ? AND comparison_status = 'PENDING'
                    AND comparison_lease_token IS NULL
                """, failure.errorCode(), failure.retryable(), requestId) > 0;
    }

    public void fail(Task task, ComparisonFailure failure) {
        jdbc.update("""
                UPDATE saved_jobs SET comparison_status = 'FAILED',
                    comparison_error_code = ?, comparison_retryable = ?,
                    comparison_next_attempt_at = NULL,
                    comparison_lease_token = NULL, comparison_lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND comparison_request_id = ? AND comparison_lease_token = ?
                    AND comparison_status = 'PENDING' AND comparison_lease_until > CURRENT_TIMESTAMP
                """, failure.errorCode(), failure.retryable(),
                task.savedJobId(), task.requestId(), task.leaseToken());
    }

    /**
     * The sweep's guarded update: PENDING rows whose lease has expired, and PENDING rows
     * with no lease requested at least {@code pendingStaleAfter} ago (their after-commit event was
     * lost), become FAILED with {@code errorCode}. Returns the ids swept. A row locked by another
     * transaction is skipped, so it can't hold up the sweep; the next pass picks it up.
     *
     * The wait is measured from comparison_next_attempt_at, set when the comparison is requested:
     * updated_at also moves when the job itself is edited, so it is only the fallback for older rows.
     *
     * The database clock judges both, as in claim and complete, so an app host whose clock runs fast
     * can't end live work.
     */
    public List<UUID> timeOutStale(String errorCode, Duration pendingStaleAfter) {
        return jdbc.queryForList("""
                UPDATE saved_jobs SET comparison_status = 'FAILED', comparison_error_code = ?,
                    comparison_retryable = TRUE, comparison_lease_token = NULL,
                    comparison_lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id IN (
                    SELECT id FROM saved_jobs
                    WHERE comparison_status = 'PENDING'
                        AND ((comparison_lease_until IS NOT NULL AND comparison_lease_until <= CURRENT_TIMESTAMP)
                            OR (comparison_lease_until IS NULL
                                AND COALESCE(comparison_next_attempt_at, updated_at)
                                    <= CURRENT_TIMESTAMP - INTERVAL '1 millisecond' * ?))
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id
                """, UUID.class, errorCode, pendingStaleAfter.toMillis());
    }
}
