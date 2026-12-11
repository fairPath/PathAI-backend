package com.job_search.fair_path.services;

import java.net.URI;
import java.net.http.HttpClient;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.job_search.fair_path.exceptions.AiServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DailyMatchInventory {
    private static final Logger log = LoggerFactory.getLogger(DailyMatchInventory.class);
    private static final int CATALOG_REFRESH_LOCK = 732019413;
    private static final Pattern REMOTE = Pattern.compile("\\b(remote|work from home|work-from-home)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HYBRID = Pattern.compile("\\bhybrid\\b", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JobService provider;
    private final DailyCatalogScope scope;
    private final DailyMatchAiClient ai;
    private final JobComparisonClient compatibility;
    private final AiRequestExecution execution;
    private final Clock clock;
    private final Duration freshness;
    private final DailyMatchDeliveryQueue deliveryQueue;
    private final LocalTime catalogTime;
    private final LocalTime catalogDeadline;
    private final Duration claimLease;
    private final int maxRefreshAttempts;
    private final Duration refreshRetryDelay;
    private final boolean periodicFullRefreshEnabled;
    private final Duration fullRefreshInterval;
    private final int olderListingStopCount;
    private final ZoneId zone;
    private final String geocodingRequestTemplate;
    private final DailyMatchEmbeddingSettings embedding;
    private final RestTemplate geocoder;
    private final int providerLimit;
    private final int shortlistLimit;
    private final int matchLimit;
    private final int minimumScore;

    DailyMatchInventory(JdbcTemplate jdbc, TransactionTemplate transactions, JobService provider, DailyCatalogScope scope,
            DailyMatchAiClient ai, JobComparisonClient compatibility, AiRequestExecution execution, Clock clock,
            RestTemplateBuilder builder, DailyMatchDeliveryQueue deliveryQueue, DailyMatchEmbeddingSettings embedding,
            @Value("${fairpath.daily-job-match.catalog-time}") String catalogTime,
            @Value("${fairpath.daily-job-match.catalog-deadline}") String catalogDeadline,
            @Value("${fairpath.daily-job-match.catalog-claim-lease}") Duration claimLease,
            @Value("${fairpath.daily-job-match.catalog-max-attempts}") int maxRefreshAttempts,
            @Value("${fairpath.daily-job-match.retry-delay}") Duration refreshRetryDelay,
            @Value("${fairpath.daily-job-match.inventory-max-age}") Duration freshness,
            @Value("${fairpath.daily-job-match.catalog-periodic-full-refresh-enabled}") boolean periodicFullRefreshEnabled,
            @Value("${fairpath.daily-job-match.catalog-full-refresh-interval}") Duration fullRefreshInterval,
            @Value("${fairpath.daily-job-match.catalog-older-listing-stop-count}") int olderListingStopCount,
            @Value("${fairpath.daily-job-match.zone}") String zone,
            @Value("${fairpath.daily-job-match.geocoding-url}") String geocodingUrl,
            @Value("${fairpath.daily-job-match.provider-timeout}") Duration providerTimeout,
            @Value("${fairpath.daily-job-match.provider-limit}") int providerLimit,
            @Value("${fairpath.daily-job-match.shortlist-limit}") int shortlistLimit,
            @Value("${fairpath.daily-job-match.match-limit}") int matchLimit,
            @Value("${fairpath.daily-job-match.minimum-score}") int minimumScore) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.provider = provider;
        this.scope = scope;
        this.ai = ai;
        this.compatibility = compatibility;
        this.execution = execution;
        this.clock = clock;
        this.freshness = freshness;
        this.deliveryQueue = deliveryQueue;
        this.catalogTime = LocalTime.parse(catalogTime);
        this.catalogDeadline = LocalTime.parse(catalogDeadline);
        if (maxRefreshAttempts < 1) throw new IllegalArgumentException("Catalog max attempts must be positive");
        this.maxRefreshAttempts = maxRefreshAttempts;
        if (!this.catalogDeadline.isAfter(this.catalogTime)) {
            throw new IllegalArgumentException("Daily Job Match catalog deadline must be after the refresh time");
        }
        this.claimLease = claimLease;
        this.refreshRetryDelay = refreshRetryDelay;
        this.periodicFullRefreshEnabled = periodicFullRefreshEnabled;
        this.fullRefreshInterval = fullRefreshInterval;
        if (olderListingStopCount < 1) {
            throw new IllegalArgumentException("Catalog older listing stop count must be positive");
        }
        this.olderListingStopCount = olderListingStopCount;
        this.zone = ZoneId.of(zone);
        URI endpoint = URI.create(geocodingUrl);
        if (!("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("Geocoding endpoint must be an HTTP(S) URL without credentials, query or fragment");
        }
        this.geocodingRequestTemplate = UriComponentsBuilder.fromUri(endpoint)
                .queryParam("name", "{location}").queryParam("countryCode", "US").queryParam("count", 1)
                .build().toUriString();
        this.embedding = embedding;
        var httpClient = HttpClient.newBuilder().connectTimeout(providerTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(providerTimeout);
        var uriFactory = new DefaultUriBuilderFactory();
        uriFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.TEMPLATE_AND_VALUES);
        this.geocoder = builder.requestFactory(() -> requestFactory).uriTemplateHandler(uriFactory).build();
        this.providerLimit = providerLimit;
        this.shortlistLimit = shortlistLimit;
        this.matchLimit = matchLimit;
        this.minimumScore = minimumScore;
    }

    public Optional<List<Match>> rank(UUID userId, String s3Key, DailyMatchCriteria criteria,
            String catalogKey) {
        if (catalogKey == null) return Optional.empty();
        var snapshot = activeSnapshot().filter(active -> active.key().equals(catalogKey)
                && active.key().startsWith(scope.keyPrefix())
                && active.refreshedAt().isAfter(clock.instant().minus(freshness)));
        if (snapshot.isEmpty()) return Optional.empty();

        Coordinates center = criteria.location().isEmpty() ? null : geocode(criteria.location());
        var resume = ai.resume(s3Key);
        if (!embedding.model().equals(resume.model())) {
            log.warn("Daily Job Match résumé embedding uses a different model than configured");
            return Optional.empty();
        }
        var catalog = snapshot.get();
        var candidates = jdbc.query("""
                WITH filter AS (
                    SELECT CAST(? AS integer) AS salary, CAST(? AS double precision) AS radius,
                        CAST(? AS double precision) AS latitude, CAST(? AS double precision) AS longitude
                )
                SELECT i.job_id, i.title, i.company, i.location, i.listing_url, i.description,
                    i.salary_min, i.salary_max, i.posted_at
                FROM daily_job_match_inventory i
                CROSS JOIN filter f
                WHERE (SELECT search_key FROM daily_job_match_search WHERE refreshed_at > 'epoch'
                       ORDER BY refreshed_at DESC, search_key DESC LIMIT 1) = ?
                    AND i.embedding_model = ?
                    AND (f.salary IS NULL OR i.salary_min >= f.salary)
                    AND (f.radius IS NULL OR (
                        NOT i.fully_remote AND i.latitude IS NOT NULL AND i.longitude IS NOT NULL
                        AND 3958.76 * acos(least(1.0, greatest(-1.0,
                            sin(radians(f.latitude)) * sin(radians(i.latitude))
                            + cos(radians(f.latitude)) * cos(radians(i.latitude))
                              * cos(radians(i.longitude - f.longitude))))) <= f.radius
                    ))
                    AND NOT EXISTS (
                        SELECT 1 FROM daily_job_match_emailed_job e WHERE e.user_id = ? AND e.job_id = i.job_id
                    )
                ORDER BY i.embedding OPERATOR(extensions.<=>) CAST(? AS extensions.vector),
                    i.posted_at DESC, i.job_id
                LIMIT ?
                """, (rs, row) -> new Listing(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getObject(7, Double.class), rs.getObject(8, Double.class),
                rs.getTimestamp(9).toInstant(), null, false),
                criteria.salaryMinimum(), criteria.radiusMiles(), center == null ? null : center.latitude(),
                center == null ? null : center.longitude(), catalog.key(), resume.model(),
                userId, DailyMatchAiClient.vector(resume.embedding(), embedding.dimensions()), shortlistLimit);

        if (candidates.isEmpty() && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT (SELECT search_key FROM daily_job_match_search WHERE refreshed_at > 'epoch'
                        ORDER BY refreshed_at DESC, search_key DESC LIMIT 1) = ?
                    AND EXISTS (SELECT 1 FROM daily_job_match_inventory WHERE embedding_model = ?)
                """, Boolean.class, catalog.key(), embedding.model()))) {
            log.warn("Daily Job Match catalog is unavailable for the configured embedding model");
            return Optional.empty();
        }

        List<Match> ranked = new ArrayList<>();
        for (Listing candidate : candidates) {
            UUID requestId = UUID.randomUUID();
            var result = execution.call(requestId,
                    () -> compatibility.compare(requestId, candidate.id(), s3Key, candidate.description()));
            if (result == null) throw new IllegalStateException("Daily Job Match scoring response did not match its request");
            if (result.matchScore() >= minimumScore) {
                ranked.add(new Match(candidate.id(), candidate.title(), candidate.company(), candidate.location(),
                        candidate.url(), candidate.salaryMin(), candidate.salaryMax(), result.matchScore(), candidate.postedAt()));
            }
        }
        return Optional.of(ranked.stream().sorted(Comparator.comparingInt(Match::score).reversed()
                .thenComparing(Match::postedAt, Comparator.reverseOrder()).thenComparing(Match::id))
                .limit(matchLimit).toList());
    }

    public void refreshWhenDue() {
        LocalTime time = clock.instant().atZone(zone).toLocalTime();
        if (!time.isBefore(catalogTime) && time.isBefore(catalogDeadline)) refreshCatalog();
    }

    public void refreshCatalog() {
        Instant now = clock.instant();
        LocalDate date = now.atZone(zone).toLocalDate();
        String key = scope.keyPrefix() + date;
        if (!beforeCatalogDeadline(now) || skipRefresh(key, date, now)) return;
        var claim = transactions.execute(tx -> claimRefresh(key, date));
        if (claim == null) return;

        var previous = activeSnapshot().filter(snapshot -> snapshot.key().startsWith(scope.keyPrefix())).orElse(null);
        if (claim.staged()) {
            publish(claim, date, previous, false, false);
            return;
        }
        if (claim.attempts() > maxRefreshAttempts) {
            finishEmpty(claim, date, previous);
            return;
        }

        boolean full = previous == null || previous.startedAt() == null || previous.fullStartedAt() == null
                || (periodicFullRefreshEnabled && !now.isBefore(previous.fullStartedAt().plus(fullRefreshInterval)))
                || Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM daily_job_match_inventory WHERE embedding_model <> ?)
                        """, Boolean.class, embedding.model()));
        Instant cutoff = full ? null : previous.startedAt();
        boolean complete = false;
        try {
            complete = scan(claim, cutoff);
        } catch (RestClientException | AiServiceException | IllegalStateException providerFailure) {
            log.warn("Daily Job Match catalog scan stopped ({})", providerFailure.getClass().getSimpleName());
        }

        if (hasStagedJobs(key)) {
            publish(claim, date, previous, full, complete);
        } else {
            finishEmpty(claim, date, previous);
        }
    }

    private boolean beforeCatalogDeadline(Instant now) {
        return now.atZone(zone).toLocalTime().isBefore(catalogDeadline);
    }

    private boolean skipRefresh(String key, LocalDate date, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM daily_job_match_search
                               WHERE claim_until > ? OR (search_key = ? AND (refresh_done OR refreshed_at > 'epoch')))
                    OR EXISTS (SELECT 1 FROM daily_job_match_delivery
                               WHERE delivery_date = ? AND kind = 'SCHEDULED' AND status = 'SENT')
                """, Boolean.class, Timestamp.from(now), key, date));
    }

    private RefreshClaim claimRefresh(String key, LocalDate date) {
        lockCatalog();
        Instant now = clock.instant();
        if (!date.equals(now.atZone(zone).toLocalDate()) || !beforeCatalogDeadline(now)
                || skipRefresh(key, date, now)) return null;

        jdbc.update("""
                DELETE FROM daily_job_match_catalog_stage WHERE search_key = ? AND embedding_model <> ?
                """, key, embedding.model());
        boolean staged = hasStagedJobs(key);
        UUID token = UUID.randomUUID();
        Instant until = now.plus(claimLease);
        var claim = jdbc.query("""
                INSERT INTO daily_job_match_search
                    (search_key, refreshed_at, refresh_started_at, refresh_attempts, claim_token, claim_until, retry_at)
                VALUES (?, 'epoch', ?, 1, ?, ?, ?)
                ON CONFLICT (search_key) DO UPDATE SET
                    refresh_started_at = CASE WHEN ? THEN daily_job_match_search.refresh_started_at
                                              ELSE EXCLUDED.refresh_started_at END,
                    refresh_attempts = daily_job_match_search.refresh_attempts + CASE WHEN ? THEN 0 ELSE 1 END,
                    claim_token = EXCLUDED.claim_token, claim_until = EXCLUDED.claim_until, retry_at = EXCLUDED.retry_at
                WHERE NOT daily_job_match_search.refresh_done
                  AND daily_job_match_search.refreshed_at = 'epoch'
                  AND (daily_job_match_search.claim_until IS NULL OR daily_job_match_search.claim_until <= ?)
                  AND (? OR daily_job_match_search.retry_at IS NULL OR daily_job_match_search.retry_at <= ?)
                RETURNING refresh_attempts, refresh_started_at
                """, (rs, row) -> new RefreshClaim(key, token, rs.getInt(1), rs.getTimestamp(2).toInstant(), staged),
                key, Timestamp.from(now), token, Timestamp.from(until), Timestamp.from(until.plus(refreshRetryDelay)),
                staged, staged, Timestamp.from(now), staged, Timestamp.from(now)).stream().findFirst().orElse(null);
        if (claim != null) {
            deliveryQueue.cancelForRefresh(date);
            jdbc.update("DELETE FROM daily_job_match_catalog_stage WHERE search_key <> ?", key);
        }
        return claim;
    }

    private void lockCatalog() {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(?)", CATALOG_REFRESH_LOCK);
    }

    private boolean hasStagedJobs(String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM daily_job_match_catalog_stage WHERE search_key = ?)
                """, Boolean.class, key));
    }

    private boolean scan(RefreshClaim claim, Instant cutoff) {
        boolean complete = true;
        for (String titleKeyword : scope.titleKeywords) {
            try {
                if (!scanRole(claim, cutoff, titleKeyword)) complete = false;
            } catch (RestClientException failure) {
                log.warn("Daily Job Match Adzuna search for {} stopped ({})", titleKeyword,
                        failure.getClass().getSimpleName());
                complete = false;
            }
        }
        return complete;
    }

    private boolean scanRole(RefreshClaim claim, Instant cutoff, String titleKeyword) {
        var first = providerPage(1, titleKeyword);
        if (first.listings().isEmpty()) return first.count() <= 0 && first.pageCount() <= 0;
        long last = first.pageCount() >= 0 ? first.pageCount()
                : 1 + (first.count() - 1) / first.listings().size();
        if (last < 1 || last > Integer.MAX_VALUE) throw new IllegalStateException("Catalog page count is out of range");
        int consecutiveOlder = 0;
        List<String> previousPageIds = List.of();
        for (long page = 1; page <= last; page++) {
            var result = page == 1 ? first : providerPage((int) page, titleKeyword);
            var listings = result.listings();
            if (listings.isEmpty()) return false;
            var pageIds = listings.stream().map(job -> job.path("id").asText()).sorted().toList();
            if (pageIds.equals(previousPageIds)) {
                log.warn("Adzuna repeated a catalog page at page {}", page);
                return false;
            }
            previousPageIds = pageIds;
            var jobs = new LinkedHashMap<String, Listing>();
            for (JsonNode node : listings) {
                Instant postedAt;
                try {
                    postedAt = Instant.parse(node.path("created").asText());
                } catch (DateTimeParseException invalidDate) {
                    consecutiveOlder = 0;
                    continue;
                }
                listing(node, postedAt).ifPresent(job -> jobs.putIfAbsent(job.id(), job));
                if (cutoff != null) {
                    consecutiveOlder = postedAt.isBefore(cutoff) ? consecutiveOlder + 1 : 0;
                    if (consecutiveOlder == olderListingStopCount) break;
                }
            }
            if (!stagePage(claim, jobs)) throw new IllegalStateException("Catalog refresh lost its claim");
            if (consecutiveOlder == olderListingStopCount) return true;
            if (page % 25 == 0) log.info("Daily Job Match catalog processed {} of {} pages for {}", page, last, titleKeyword);
        }
        return true;
    }

    private void publish(RefreshClaim claim, LocalDate date, Snapshot previous, boolean full, boolean complete) {
        boolean published = Boolean.TRUE.equals(transactions.execute(tx -> {
            lockCatalog();
            Instant now = clock.instant();
            // A partial publication has no safe incremental cutoff for the next refresh.
            Instant nextCutoff = complete ? claim.startedAt() : null;
            if (!finishClaim(claim, date, now, Timestamp.from(now), nextCutoff,
                    (full && complete) || previous == null || previous.fullStartedAt() == null
                            ? claim.startedAt() : previous.fullStartedAt())) return false;
            if (previous == null || complete) {
                jdbc.update("""
                        DELETE FROM daily_job_match_inventory i
                        WHERE NOT EXISTS (SELECT 1 FROM daily_job_match_catalog_stage s
                                          WHERE s.search_key = ? AND s.job_id = i.job_id)
                          AND (? OR i.posted_at < ?)
                        """, claim.key(), previous == null || full,
                        Timestamp.from(claim.startedAt().minus(Duration.ofDays(scope.maxDaysOld))));
            }
            jdbc.update("""
                    INSERT INTO daily_job_match_inventory
                        (job_id, title, company, location, listing_url, description, salary_min, salary_max,
                         posted_at, latitude, longitude, fully_remote, embedding_model, embedding)
                    SELECT s.job_id, s.title, s.company, s.location, s.listing_url, s.description, s.salary_min,
                           s.salary_max, s.posted_at, s.latitude, s.longitude, s.fully_remote,
                           s.embedding_model, COALESCE(s.embedding, i.embedding)
                    FROM daily_job_match_catalog_stage s
                    LEFT JOIN daily_job_match_inventory i ON i.job_id = s.job_id AND i.embedding_model = s.embedding_model
                    WHERE s.search_key = ?
                    ON CONFLICT (job_id) DO UPDATE SET
                        title = EXCLUDED.title, company = EXCLUDED.company, location = EXCLUDED.location,
                        listing_url = EXCLUDED.listing_url, description = EXCLUDED.description,
                        salary_min = EXCLUDED.salary_min, salary_max = EXCLUDED.salary_max, posted_at = EXCLUDED.posted_at,
                        latitude = EXCLUDED.latitude, longitude = EXCLUDED.longitude, fully_remote = EXCLUDED.fully_remote,
                        embedding_model = EXCLUDED.embedding_model, embedding = EXCLUDED.embedding
                    WHERE daily_job_match_inventory.embedding_model <> EXCLUDED.embedding_model OR ?
                    """, claim.key(), complete || previous == null);
            queueBeforeDeadline(date, claim.key());
            jdbc.update("DELETE FROM daily_job_match_catalog_stage WHERE search_key = ?", claim.key());
            jdbc.update("""
                    DELETE FROM daily_job_match_search
                    WHERE search_key LIKE ? AND search_key < ? AND refreshed_at < ?
                    """, scope.keyPrefix() + "%", scope.keyPrefix() + date.minusDays(2), Timestamp.from(now.minus(freshness)));
            return true;
        }));
        if (published) log.info("Daily Job Match catalog published ({})", complete ? "complete" : "partial");
    }

    private void finishEmpty(RefreshClaim claim, LocalDate date, Snapshot previous) {
        transactions.executeWithoutResult(tx -> {
            lockCatalog();
            Instant now = clock.instant();
            if (claim.attempts() < maxRefreshAttempts) {
                jdbc.update("""
                        UPDATE daily_job_match_search SET claim_token = NULL, claim_until = NULL, retry_at = ?
                        WHERE search_key = ? AND claim_token = ? AND NOT refresh_done
                        """, Timestamp.from(now.plus(refreshRetryDelay)), claim.key(), claim.token());
            } else if (finishClaim(claim, date, now, Timestamp.from(Instant.EPOCH), claim.startedAt(), null)
                    && previous != null && previous.refreshedAt().isAfter(now.minus(freshness))) {
                queueBeforeDeadline(date, previous.key());
            }
        });
    }

    private void queueBeforeDeadline(LocalDate date, String catalogKey) {
        Instant now = clock.instant();
        if (date.equals(now.atZone(zone).toLocalDate()) && beforeCatalogDeadline(now)) {
            deliveryQueue.enqueue(date, catalogKey, now);
        }
    }

    private boolean finishClaim(RefreshClaim claim, LocalDate date, Instant now,
            Timestamp refreshedAt, Instant nextCutoff, Instant fullStartedAt) {
        return date.equals(now.atZone(zone).toLocalDate()) && jdbc.update("""
                UPDATE daily_job_match_search
                SET refreshed_at = ?, refresh_started_at = ?, full_refresh_started_at = ?, refresh_done = true,
                    claim_token = NULL, claim_until = NULL, retry_at = NULL
                WHERE search_key = ? AND claim_token = ? AND NOT refresh_done AND claim_until > ?
                """, refreshedAt, nextCutoff == null ? null : Timestamp.from(nextCutoff),
                fullStartedAt == null ? null : Timestamp.from(fullStartedAt),
                claim.key(), claim.token(), Timestamp.from(now)) == 1;
    }

    private Optional<Snapshot> activeSnapshot() {
        return jdbc.query("""
                SELECT search_key, refreshed_at, refresh_started_at, full_refresh_started_at
                FROM daily_job_match_search WHERE refreshed_at > 'epoch'
                ORDER BY refreshed_at DESC, search_key DESC LIMIT 1
                """, (rs, row) -> new Snapshot(rs.getString(1), rs.getTimestamp(2).toInstant(),
                instantOrNull(rs.getTimestamp(3)), instantOrNull(rs.getTimestamp(4))))
                .stream().findFirst();
    }

    private Instant instantOrNull(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private JobService.CatalogPage providerPage(int page, String titleKeyword) {
        try {
            return provider.catalogPage(page, providerLimit, titleKeyword);
        } catch (RestClientResponseException failure) {
            if (!failure.getStatusCode().is5xxServerError() && failure.getStatusCode().value() != 429) throw failure;
        } catch (RestClientException | IllegalStateException transientFailure) {
            // One retry for an unavailable or malformed provider response.
        }
        return provider.catalogPage(page, providerLimit, titleKeyword);
    }

    private boolean stagePage(RefreshClaim claim, Map<String, Listing> listings) {
        if (listings.isEmpty()) return renewClaim(claim);
        var vectorsByJob = new HashMap<String, String>();
        var named = new NamedParameterJdbcTemplate(jdbc);
        var existing = new HashSet<String>();
        named.query("""
                SELECT job_id, description FROM daily_job_match_inventory WHERE job_id IN (:ids) AND embedding_model = :model
                UNION ALL
                SELECT job_id, NULL FROM daily_job_match_catalog_stage WHERE search_key = :key AND job_id IN (:ids)
                """, Map.of("ids", listings.keySet(), "model", embedding.model(), "key", claim.key()), row -> {
            String id = row.getString("job_id");
            String description = row.getString("description");
            if (description == null || description.equals(listings.get(id).description())) existing.add(id);
        });
        var fresh = listings.values().stream().filter(job -> !existing.contains(job.id())).toList();
        if (!fresh.isEmpty()) {
            var vectors = ai.jobs(fresh.stream().map(job -> limit(job.description())).toList());
            if (!embedding.model().equals(vectors.model())) {
                throw new IllegalStateException("Catalog embedding model does not match configuration");
            }
            for (int index = 0; index < fresh.size(); index++) {
                vectorsByJob.put(fresh.get(index).id(),
                        DailyMatchAiClient.vector(vectors.embeddings().get(index), embedding.dimensions()));
            }
        }
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            if (!renewClaim(claim)) return false;
            List<Object[]> rows = listings.values().stream().map(job -> new Object[]{
                    claim.key(), job.id(), job.title(), job.company(), job.location(), job.url(), job.description(),
                    job.salaryMin(), job.salaryMax(), Timestamp.from(job.postedAt()),
                    job.coordinates() == null ? null : job.coordinates().latitude(),
                    job.coordinates() == null ? null : job.coordinates().longitude(), job.remote(),
                    embedding.model(), vectorsByJob.get(job.id())}).toList();
            jdbc.batchUpdate("""
                    INSERT INTO daily_job_match_catalog_stage
                        (search_key, job_id, title, company, location, listing_url, description, salary_min, salary_max,
                         posted_at, latitude, longitude, fully_remote, embedding_model, embedding)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS extensions.vector))
                    ON CONFLICT (search_key, job_id) DO NOTHING
                    """, rows);
            return true;
        }));
    }

    private boolean renewClaim(RefreshClaim claim) {
        Instant now = clock.instant();
        if (!claim.key().equals(scope.keyPrefix() + now.atZone(zone).toLocalDate())) return false;
        Instant until = now.plus(claimLease);
        return jdbc.update("""
                UPDATE daily_job_match_search SET claim_until = ?, retry_at = ?
                WHERE search_key = ? AND claim_token = ? AND NOT refresh_done AND claim_until > ?
                """, Timestamp.from(until), Timestamp.from(until.plus(refreshRetryDelay)),
                claim.key(), claim.token(), Timestamp.from(now)) == 1;
    }

    public void validateLocation(String location) {
        if (!location.isEmpty()) geocode(location);
    }

    private Coordinates geocode(String location) {
        var response = geocoder.getForObject(geocodingRequestTemplate, JsonNode.class, location);
        var coordinates = response == null ? null : coordinates(response.path("results").path(0));
        if (coordinates == null) throw new ResponseStatusException(
                HttpStatus.UNPROCESSABLE_ENTITY, "Enter a valid US city or ZIP code");
        return coordinates;
    }

    private Optional<Listing> listing(JsonNode node, Instant postedAt) {
        String id = node.path("id").asText();
        String title = node.path("title").asText();
        String description = node.path("description").asText();
        String url = node.path("redirect_url").asText();
        if (id.isBlank() || id.length() > 200 || !scope.matchesTitle(title) || description.isBlank()
                || !(url.startsWith("https://") || url.startsWith("http://"))) return Optional.empty();
        return Optional.of(new Listing(id, title, node.path("company").path("display_name").asText(),
                node.path("location").path("display_name").asText(), url, description,
                number(node.path("salary_min")), number(node.path("salary_max")), postedAt,
                coordinates(node), fullyRemote(title, node.path("location").path("display_name").asText(), description)));
    }

    private boolean fullyRemote(String title, String location, String description) {
        String text = title + " " + location + " " + description;
        return REMOTE.matcher(text).find() && !HYBRID.matcher(text).find();
    }

    private Double number(JsonNode node) {
        return node.isNumber() ? node.asDouble() : null;
    }

    private String limit(String text) {
        return text.length() <= embedding.maxInputChars() ? text : text.substring(0, text.offsetByCodePoints(0,
                Math.min(embedding.maxInputChars(), text.codePointCount(0, text.length()))));
    }

    private Coordinates coordinates(JsonNode node) {
        Double latitude = number(node.path("latitude"));
        Double longitude = number(node.path("longitude"));
        if (latitude == null || longitude == null || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) return null;
        return new Coordinates(latitude, longitude);
    }

    private record Coordinates(double latitude, double longitude) {}
    private record RefreshClaim(String key, UUID token, int attempts, Instant startedAt, boolean staged) {}
    private record Snapshot(String key, Instant refreshedAt, Instant startedAt, Instant fullStartedAt) {}
    private record Listing(String id, String title, String company, String location, String url, String description,
            Double salaryMin, Double salaryMax, Instant postedAt, Coordinates coordinates,
            boolean remote) {}
    public record Match(String id, String title, String company, String location, String url,
            Double salaryMin, Double salaryMax, int score, Instant postedAt) {}
}
