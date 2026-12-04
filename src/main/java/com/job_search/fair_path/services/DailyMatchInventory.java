package com.job_search.fair_path.services;

import java.net.URI;
import java.net.http.HttpClient;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Service
public class DailyMatchInventory {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DailyMatchInventory.class);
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
    private final boolean periodicFullRefreshEnabled;
    private final Duration fullRefreshInterval;
    private final int olderListingStopCount;
    private final ZoneId zone;
    private final String geocodingRequestTemplate;
    private final String embeddingModel;
    private final RestTemplate geocoder;
    private final int providerLimit;
    private final int shortlistLimit;
    private final int matchLimit;
    private final int minimumScore;

    DailyMatchInventory(JdbcTemplate jdbc, TransactionTemplate transactions, JobService provider, DailyCatalogScope scope,
            DailyMatchAiClient ai, JobComparisonClient compatibility, AiRequestExecution execution, Clock clock, RestTemplateBuilder builder,
            @Value("${fairpath.daily-job-match.inventory-max-age}") Duration freshness,
            @Value("${fairpath.daily-job-match.catalog-periodic-full-refresh-enabled}") boolean periodicFullRefreshEnabled,
            @Value("${fairpath.daily-job-match.catalog-full-refresh-interval}") Duration fullRefreshInterval,
            @Value("${fairpath.daily-job-match.catalog-older-listing-stop-count}") int olderListingStopCount,
            @Value("${fairpath.daily-job-match.zone}") String zone,
            @Value("${fairpath.daily-job-match.embedding-model}") String embeddingModel,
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
        this.embeddingModel = embeddingModel;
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

    public Optional<List<Match>> rank(UUID userId, String s3Key, DailyMatchCriteria criteria) {
        Instant now = clock.instant();
        var snapshot = jdbc.query("""
                SELECT search_key, refreshed_at FROM daily_job_match_search
                WHERE search_key LIKE ? AND refreshed_at >= ?
                ORDER BY refreshed_at DESC LIMIT 1
                """, (rs, row) -> new Snapshot(rs.getString(1), rs.getTimestamp(2).toInstant()),
                scope.keyPrefix() + "%", Timestamp.from(now.minus(freshness))).stream().findFirst();
        if (snapshot.isEmpty()) return Optional.empty();

        Coordinates center = criteria.location().isEmpty() ? null : geocode(criteria.location());
        var resume = ai.resume(s3Key);
        var catalog = snapshot.get();
        var candidates = jdbc.query("""
                WITH filter AS (
                    SELECT CAST(? AS integer) AS salary, CAST(? AS double precision) AS radius,
                        CAST(? AS double precision) AS latitude, CAST(? AS double precision) AS longitude
                )
                SELECT i.job_id, i.title, i.company, i.location, i.listing_url, i.description,
                    i.salary_min, i.salary_max, i.posted_at
                FROM daily_job_match_inventory i
                JOIN daily_job_match_search_listing sl ON sl.job_id = i.job_id
                CROSS JOIN filter f
                WHERE sl.search_key = ? AND i.embedding_model = ? AND (COALESCE(sl.expires_at, i.expires_at) IS NULL OR COALESCE(sl.expires_at, i.expires_at) > ?)
                    AND (f.salary IS NULL OR i.salary_min >= f.salary)
                    AND (f.radius IS NULL OR (
                        NOT sl.fully_remote AND sl.latitude IS NOT NULL AND sl.longitude IS NOT NULL
                        AND 3958.76 * acos(least(1.0, greatest(-1.0,
                            sin(radians(f.latitude)) * sin(radians(sl.latitude))
                            + cos(radians(f.latitude)) * cos(radians(sl.latitude))
                              * cos(radians(sl.longitude - f.longitude))))) <= f.radius
                    ))
                    AND NOT EXISTS (
                        SELECT 1 FROM daily_job_match_emailed_job e WHERE e.user_id = ? AND e.job_id = i.job_id
                    )
                ORDER BY i.embedding OPERATOR(extensions.<=>) CAST(? AS extensions.vector),
                    i.posted_at DESC, i.job_id
                LIMIT ?
                """, (rs, row) -> new Listing(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getObject(7, Double.class), rs.getObject(8, Double.class),
                rs.getTimestamp(9).toInstant(), null, null, false),
                criteria.salaryMinimum(), criteria.radiusMiles(), center == null ? null : center.latitude(),
                center == null ? null : center.longitude(), catalog.key(), resume.model(), Timestamp.from(now),
                userId, DailyMatchAiClient.vector(resume.embedding()), shortlistLimit);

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
        if (ranked.isEmpty() && !catalog.refreshedAt().atZone(zone).toLocalDate().equals(now.atZone(zone).toLocalDate())) return Optional.empty();
        return Optional.of(ranked.stream().sorted(Comparator.comparingInt(Match::score).reversed()
                .thenComparing(Match::postedAt, Comparator.reverseOrder()).thenComparing(Match::id))
                .limit(matchLimit).toList());
    }

    public void refreshCatalog() {
        Instant started = clock.instant();
        String key = scope.keyPrefix() + started.atZone(zone).toLocalDate();
        var previous = jdbc.query("""
                SELECT search_key, refresh_started_at, full_refresh_started_at
                FROM daily_job_match_search
                WHERE search_key LIKE ? AND refreshed_at > 'epoch'
                    AND search_key < ?
                ORDER BY search_key DESC LIMIT 1
                """, (rs, row) -> new RefreshCursor(rs.getString(1),
                        instantOrNull(rs.getTimestamp(2)), instantOrNull(rs.getTimestamp(3))), scope.keyPrefix() + "%", key)
                .stream().findFirst().orElse(null);
        boolean full = previous == null || previous.startedAt() == null || previous.fullStartedAt() == null
                || (periodicFullRefreshEnabled && !started.isBefore(previous.fullStartedAt().plus(fullRefreshInterval)))
                || Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM daily_job_match_search_listing sl
                            JOIN daily_job_match_inventory i USING (job_id)
                            WHERE sl.search_key = ? AND i.embedding_model <> ?
                        )
                        """, Boolean.class, previous.key(), embeddingModel));
        Instant cutoff = full ? null : previous.startedAt();

        if (jdbc.update("""
                INSERT INTO daily_job_match_search (search_key, refreshed_at) VALUES (?, 'epoch')
                ON CONFLICT (search_key) DO NOTHING
                """, key) == 0) return;

        try {
            var first = providerPage(1);
            if (first.listings().isEmpty() && (first.count() > 0 || first.pageCount() > 0)) {
                throw new IllegalStateException("Catalog first page was unexpectedly empty");
            }
            // The first page can be smaller than requested if Adzuna caps page size.
            long last = first.pageCount() >= 0 ? first.pageCount() :
                    first.listings().isEmpty() ? 0 : 1 + (first.count() - 1) / first.listings().size();
            if (last > Integer.MAX_VALUE) throw new IllegalStateException("Catalog page count is out of range");
            long pagesRead = 0;
            int consecutiveOlder = 0;
            List<String> previousPageIds = List.of();
            for (long page = 1; page <= last; page++) {
                var result = page == 1 ? first : providerPage((int) page);
                if (result.listings().isEmpty()) {
                    throw new IllegalStateException("Catalog ended before its advertised final page");
                }
                pagesRead++;
                var pageIds = result.listings().stream().map(job -> job.path("id").asText())
                        .sorted().toList();
                if (pageIds.equals(previousPageIds)) {
                    log.warn("Adzuna repeated a full catalog page at page {}; publishing distinct listings returned", page);
                    break;
                }
                previousPageIds = pageIds;
                var listings = result.listings();
                if (cutoff != null) {
                    for (int index = 0; index < listings.size(); index++) {
                        var postedAt = Instant.parse(listings.get(index).path("created").asText());
                        consecutiveOlder = postedAt.isBefore(cutoff) ? consecutiveOlder + 1 : 0;
                        if (consecutiveOlder == olderListingStopCount) {
                            listings = listings.subList(0, index + 1);
                            break;
                        }
                    }
                }
                savePage(key, listings);
                if (consecutiveOlder == olderListingStopCount) break;
                if (pagesRead % 25 == 0) {
                    log.info("Daily Job Match catalog processed {} of {} provider pages", pagesRead, last);
                }
            }

            transactions.executeWithoutResult(tx -> {
                if (!full) carryForward(previous.key(), key, started);
                jdbc.update("""
                        UPDATE daily_job_match_search
                        SET refreshed_at = ?, refresh_started_at = ?, full_refresh_started_at = ?
                        WHERE search_key = ?
                        """, Timestamp.from(clock.instant()), Timestamp.from(started),
                        Timestamp.from(full ? started : previous.fullStartedAt()), key);
                pruneInventory(key);
            });
            log.info("Daily Job Match US catalog refreshed ({} refresh, {} pages)", full ? "full" : "incremental", pagesRead);
        } catch (RuntimeException failure) {
            jdbc.update("DELETE FROM daily_job_match_search WHERE search_key = ?", key);
            throw failure;
        }
        jdbc.update("""
                    DELETE FROM daily_job_match_search
                    WHERE search_key LIKE ? AND search_key < ?
                    """, scope.keyPrefix() + "%", scope.keyPrefix() + LocalDate.now(clock.withZone(zone)).minusDays(2));
    }

    private void pruneInventory(String key) {
        int removed = jdbc.update("""
                DELETE FROM daily_job_match_inventory i
                WHERE NOT EXISTS (
                    SELECT 1
                    FROM daily_job_match_search_listing sl
                    JOIN daily_job_match_search s ON s.search_key = sl.search_key
                    WHERE sl.job_id = i.job_id
                      AND (s.search_key >= ? OR s.search_key NOT LIKE ? OR s.refreshed_at = 'epoch')
                )
                """, key, scope.keyPrefix() + "%");
        log.info("Daily Job Match pruned {} jobs outside the current catalog", removed);
    }

    private void carryForward(String from, String to, Instant now) {
        jdbc.update("""
                INSERT INTO daily_job_match_search_listing
                    (search_key, job_id, latitude, longitude, fully_remote, expires_at)
                SELECT ?, sl.job_id, sl.latitude, sl.longitude, sl.fully_remote, sl.expires_at
                FROM daily_job_match_search_listing sl JOIN daily_job_match_inventory i ON i.job_id = sl.job_id
                WHERE sl.search_key = ? AND (sl.expires_at IS NULL OR sl.expires_at > ?)
                    AND i.posted_at >= ?
                ON CONFLICT (search_key, job_id) DO NOTHING
                """, to, from, Timestamp.from(now), Timestamp.from(now.minus(Duration.ofDays(scope.maxDaysOld))));
    }

    private Instant instantOrNull(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private JobService.CatalogPage providerPage(int page) {
        try {
            return provider.catalogPage(page, providerLimit);
        } catch (RestClientResponseException failure) {
            if (!failure.getStatusCode().is5xxServerError() && failure.getStatusCode().value() != 429) throw failure;
        } catch (RestClientException | IllegalStateException transientFailure) {
            // One retry for an unavailable or malformed provider response.
        }
        return provider.catalogPage(page, providerLimit);
    }

    private void savePage(String key, List<JsonNode> page) {
        var listings = new LinkedHashMap<String, Listing>();
        page.stream().map(this::listing).flatMap(Optional::stream)
                .forEach(job -> listings.putIfAbsent(job.id(), job));
        if (listings.isEmpty()) return;
        var named = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc);
        var existing = new java.util.HashSet<>(named.queryForList("""
                SELECT job_id FROM daily_job_match_inventory WHERE job_id IN (:ids) AND embedding_model = :model
                """, java.util.Map.of("ids", listings.keySet(), "model", embeddingModel), String.class));
        var fresh = listings.values().stream().filter(job -> !existing.contains(job.id())).toList();
        var vectors = fresh.isEmpty() ? null : ai.jobs(fresh.stream().map(job -> limit(job.description())).toList());
        if (vectors != null && !embeddingModel.equals(vectors.model())) {
            throw new IllegalStateException("Catalog embedding model does not match configuration");
        }
        transactions.executeWithoutResult(tx -> {
            if (!fresh.isEmpty()) {
                List<Object[]> rows = new ArrayList<>();
                for (int index = 0; index < fresh.size(); index++) {
                    var job = fresh.get(index);
                    rows.add(new Object[]{job.id(), job.title(), job.company(), job.location(), job.url(),
                            job.description(), job.salaryMin(), job.salaryMax(), Timestamp.from(job.postedAt()),
                            nullableTimestamp(job.expiresAt()), vectors.model(),
                            DailyMatchAiClient.vector(vectors.embeddings().get(index))});
                }
                jdbc.batchUpdate("""
                        INSERT INTO daily_job_match_inventory (job_id, title, company, location, listing_url, description,
                            salary_min, salary_max, posted_at, expires_at, embedding_model, embedding)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS extensions.vector))
                        ON CONFLICT (job_id) DO UPDATE SET embedding = EXCLUDED.embedding,
                            embedding_model = EXCLUDED.embedding_model, description = EXCLUDED.description
                        WHERE daily_job_match_inventory.embedding_model <> EXCLUDED.embedding_model
                        """, rows);
            }
            List<Object[]> membership = listings.values().stream().map(job -> new Object[]{
                    key, job.id(), job.coordinates() == null ? null : job.coordinates().latitude(),
                    job.coordinates() == null ? null : job.coordinates().longitude(), job.remote(),
                    nullableTimestamp(job.expiresAt())}).toList();
            jdbc.batchUpdate("""
                    INSERT INTO daily_job_match_search_listing (search_key, job_id, latitude, longitude, fully_remote, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (search_key, job_id) DO NOTHING
                    """, membership);
        });
    }

    private Timestamp nullableTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    public void validateLocation(String location) {
        if (!location.isEmpty()) geocode(location);
    }

    private Coordinates geocode(String location) {
        var response = geocoder.getForObject(geocodingRequestTemplate, JsonNode.class, location);
        var coordinates = response == null ? null : coordinates(response.path("results").path(0));
        if (coordinates == null) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "Enter a valid US city or ZIP code");
        return coordinates;
    }

    private Optional<Listing> listing(JsonNode node) {
        String id = node.path("id").asText();
        String title = node.path("title").asText();
        String description = node.path("description").asText();
        String url = node.path("redirect_url").asText();
        if (id.isBlank() || id.length() > 200 || title.isBlank() || description.isBlank()
                || !(url.startsWith("https://") || url.startsWith("http://"))) return Optional.empty();
        Instant postedAt = Instant.parse(node.path("created").asText());
        Instant expiresAt = node.path("expires_at").isTextual() ? Instant.parse(node.path("expires_at").asText()) : null;
        return Optional.of(new Listing(id, title, node.path("company").path("display_name").asText(),
                node.path("location").path("display_name").asText(), url, description,
                number(node.path("salary_min")), number(node.path("salary_max")), postedAt, expiresAt,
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
        return text.length() <= 12000 ? text : text.substring(0, text.offsetByCodePoints(0,
                Math.min(12000, text.codePointCount(0, text.length()))));
    }

    private Coordinates coordinates(JsonNode node) {
        Double latitude = number(node.path("latitude"));
        Double longitude = number(node.path("longitude"));
        if (latitude == null || longitude == null || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) return null;
        return new Coordinates(latitude, longitude);
    }

    private record Coordinates(double latitude, double longitude) {}
    private record RefreshCursor(String key, Instant startedAt, Instant fullStartedAt) {}
    private record Snapshot(String key, Instant refreshedAt) {}
    private record Listing(String id, String title, String company, String location, String url, String description,
            Double salaryMin, Double salaryMax, Instant postedAt, Instant expiresAt, Coordinates coordinates,
            boolean remote) {}
    public record Match(String id, String title, String company, String location, String url,
            Double salaryMin, Double salaryMax, int score, Instant postedAt) {}
}
