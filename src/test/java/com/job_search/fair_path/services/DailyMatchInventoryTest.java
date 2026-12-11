package com.job_search.fair_path.services;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.job_search.fair_path.entity.User;
import com.job_search.fair_path.entity.Resume;
import com.job_search.fair_path.repository.ResumeRepository;
import com.job_search.fair_path.repository.UserRepository;
import com.job_search.fair_path.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.ResourceAccessException;

class DailyMatchInventoryTest extends IntegrationTestBase {
    private static final String SOFTWARE_ENGINEER = "Software Engineer";
    private static final String BACKEND_ENGINEER = "Backend Engineer";

    @Autowired DailyMatchInventory inventory;
    @Autowired DailyCatalogScope scope;
    @Autowired UserRepository users;
    @Autowired ResumeRepository resumes;
    @Autowired DailyJobMatchService service;
    @Autowired DailyMatchDeliveryQueue queue;
    @Autowired EmailService email;
    @MockitoBean JavaMailSender mail;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean JobService provider;
    @MockitoBean DailyMatchAiClient ai;
    @MockitoBean JobComparisonClient compatibility;

    @DynamicPropertySource
    static void geocoder(DynamicPropertyRegistry registry) {
        registry.add("fairpath.daily-job-match.embedding-model", () -> "test");
        registry.add("fairpath.daily-job-match.geocoding-url", () -> aiService.baseUrl() + "/geocode");
        registry.add("fairpath.daily-job-match.catalog-max-days-old", () -> "10");
        registry.add("fairpath.daily-job-match.catalog-title-keywords", () -> SOFTWARE_ENGINEER + "," + BACKEND_ENGINEER);
    }

    @BeforeEach
    void noBackendEngineerResultsByDefault() {
        when(provider.catalogPage(eq(1), anyInt(), eq(BACKEND_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(), 0, 0));
    }

    @Test
    void publishesOnlyMatchingTitlesAcrossRoleSearches() {
        at("2026-12-12T12:00:00Z");
        mockEmbeddings();
        var unrelated = listing("unrelated", "2026-12-12T11:30:00Z")
                .put("title", "Technical Recruiter").put("description", "Recruit software engineers");
        var software = listing("software", "2026-12-12T11:00:00Z");
        var backend = listing("backend", "2026-12-12T10:00:00Z").put("title", "Senior Back-End Engineer");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(unrelated), 2, 2));
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(software), 2, 2));
        when(provider.catalogPage(eq(1), anyInt(), eq(BACKEND_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(software, backend), 1, 2));

        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactlyInAnyOrder("software", "backend");
        verify(ai, times(2)).jobs(eq(List.of("Build APIs")));
    }

    @Test
    void incrementalRefreshCarriesEligibleJobsForwardEvenAfterTheFullRefreshInterval() {
        at("2026-12-02T12:00:00Z");
        var old = listing("older", "2026-11-27T12:00:00Z");
        var aging = listing("aging", "2026-11-27T12:00:00Z");
        var newest = listing("new", "2026-12-03T11:00:00Z");
        mockEmbeddings();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(old, aging), 1, 2));
        inventory.refreshCatalog();

        at("2026-12-03T12:00:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(newest, old), 3, 5));
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing("older-2", "2026-12-02T11:59:59Z"),
                        listing("older-3", "2026-12-02T11:59:58Z"),
                        listing("after-stop", "2026-12-02T11:59:57Z")), 3, 5));
        inventory.refreshCatalog();
        verify(provider, never()).catalogPage(eq(3), anyInt(), eq(SOFTWARE_ENGINEER));
        assertThat(catalogJobs()).containsExactlyInAnyOrder("new", "older", "aging", "older-2", "older-3");
        verify(ai, times(3)).jobs(anyList());

        at("2026-12-10T12:00:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(newest), 1, 1));
        inventory.refreshCatalog();
        assertThat(catalogJobs()).containsExactlyInAnyOrder("new", "older-2", "older-3");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_job_match_inventory", Integer.class)).isEqualTo(3);
        verify(ai, times(3)).jobs(anyList());
    }

    @Test
    void refreshReembedsExistingJobsUnderTheConfiguredModel() {
        at("2026-12-02T12:00:00Z");
        var listing = listing("existing", "2026-12-02T12:00:00Z");
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.jobs(anyList())).thenReturn(
                new DailyMatchAiClient.JobVectors(UUID.randomUUID(), "test", List.of(vector)));
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing), 1, 1));
        inventory.refreshCatalog();
        jdbc.update("UPDATE daily_job_match_inventory SET embedding_model = 'previous'");

        at("2026-12-03T12:00:00Z");
        inventory.refreshCatalog();
        assertThat(jdbc.queryForObject("SELECT embedding_model FROM daily_job_match_inventory", String.class))
                .isEqualTo("test");
        verify(ai, times(2)).jobs(anyList());
    }

    @Test
    void skipsMalformedDatesAndUpdatesMetadataOnACompleteRefresh() {
        at("2026-12-11T12:00:00Z");
        mockEmbeddings();
        var original = listing("existing", "2026-12-11T11:00:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(original), 1, 1));
        inventory.refreshCatalog();

        at("2026-12-12T12:00:00Z");
        var updated = listing("existing", "2026-12-12T11:00:00Z")
                .put("title", "Senior Software Engineer").put("description", "Improve APIs")
                .put("redirect_url", "https://example.invalid/updated").put("salary_min", 100000)
                .put("salary_max", 120000);
        updated.putObject("company").put("display_name", "Updated Company");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing("bad-date", "invalid"), updated), 2, 3));
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing("later-page", "2026-12-12T10:00:00Z")), 2, 3));
        inventory.refreshCatalog();

        assertThat(catalogJobs()).containsExactlyInAnyOrder("existing", "later-page");
        assertThat(jdbc.queryForMap("""
                SELECT title, description, company, listing_url, salary_min, salary_max,
                    posted_at = '2026-12-12T11:00:00Z'::timestamptz AS updated_date
                FROM daily_job_match_inventory WHERE job_id = 'existing'
                """)).containsEntry("title", "Senior Software Engineer").containsEntry("description", "Improve APIs")
                .containsEntry("company", "Updated Company").containsEntry("listing_url", "https://example.invalid/updated")
                .containsEntry("salary_min", 100000.0).containsEntry("salary_max", 120000.0)
                .containsEntry("updated_date", true);
        verify(ai).jobs(List.of("Improve APIs"));
    }

    @Test
    void doesNotSendADigestUntilTheResumeAndPublishedJobsUseTheConfiguredModel() throws Exception {
        at("2026-12-12T12:00:00Z");
        subscribe();
        mockEmbeddings();
        var job = listing("job", "2026-12-12T11:00:00Z").put("salary_min", 100000);
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(job), 1, 1));
        inventory.refreshCatalog();
        jdbc.update("UPDATE daily_job_match_delivery SET status = 'CANCELED' WHERE kind = 'IMMEDIATE'");
        jdbc.update("UPDATE daily_job_match_inventory SET embedding_model = 'previous'");
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.resume("resume.pdf"))
                .thenReturn(new DailyMatchAiClient.ResumeVector(UUID.randomUUID(), "previous", vector))
                .thenReturn(new DailyMatchAiClient.ResumeVector(UUID.randomUUID(), "test", vector));
        when(compatibility.compare(any(), eq("job"), eq("resume.pdf"), anyString()))
                .thenReturn(new JobComparisonClient.Result(91, List.of(), List.of(), "", List.of(), 90, 92, "Test."));
        when(mail.createMimeMessage()).thenReturn(new jakarta.mail.internet.MimeMessage((jakarta.mail.Session) null));

        service.deliverPending();
        assertThat(scheduledStatus()).isEqualTo("PENDING");
        at("2026-12-12T12:15:00Z");
        service.deliverPending();
        assertThat(scheduledStatus()).isEqualTo("PENDING");
        verifyNoInteractions(mail, compatibility);

        jdbc.update("UPDATE daily_job_match_inventory SET embedding_model = 'test'");
        at("2026-12-12T12:30:00Z");
        service.deliverPending();
        assertThat(scheduledStatus()).isEqualTo("SENT");
        verify(mail).send(any(jakarta.mail.internet.MimeMessage.class));
    }

    @Test
    void geocodingKeepsLocationInTheQueryAndDoesNotFollowRedirects() {
        String location = "St. John's + Harbor";
        aiService.stubFor(get(urlPathEqualTo("/geocode"))
                .withQueryParam("name", equalTo(location)).withQueryParam("countryCode", equalTo("US"))
                .withQueryParam("count", equalTo("1"))
                .willReturn(okJson("{\"results\":[{\"latitude\":40.75,\"longitude\":-73.99}]}")));
        inventory.validateLocation(location);

        aiService.stubFor(get(urlPathEqualTo("/geocode")).withQueryParam("name", equalTo("Redirect City"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", aiService.baseUrl() + "/other")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inventory.validateLocation("Redirect City"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        aiService.verify(0, getRequestedFor(urlPathEqualTo("/other")));
    }

    @Test
    void partialRefreshKeepsOlderJobsAndQueuesOnlyAfterPublishing() {
        at("2026-12-01T12:00:00Z");
        mockEmbeddings();
        var old = listing("older", "2026-12-01T11:00:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(old), 1, 1));
        inventory.refreshCatalog();

        at("2026-12-12T12:00:00Z");
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenAnswer(call -> {
            assertThat(queuedCatalogs()).isEmpty();
            assertThat(catalogJobs()).containsExactly("older");
            return new JobService.CatalogPage(List.of(listing("next", "2026-12-12T11:00:00Z")), 2, 2);
        });
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER))).thenThrow(new ResourceAccessException("synthetic outage"));
        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactlyInAnyOrder("older", "next");
        assertThat(queuedCatalogs()).containsExactly(scope.keyPrefix() + "2026-12-12");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_job_match_catalog_stage", Integer.class)).isZero();
        inventory.refreshWhenDue();
        assertThat(queuedCatalogs()).hasSize(1);
    }

    @Test
    void nextRefreshChecksAllEligiblePagesAfterAPartialPublication() {
        at("2026-12-11T15:45:00Z");
        mockEmbeddings();
        var first = listing("first", "2026-12-11T15:30:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(first), 2, 2));
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenThrow(new ResourceAccessException("synthetic outage"));
        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactly("first");
        assertThat(jdbc.queryForObject("""
                SELECT refreshed_at > 'epoch' AND refresh_started_at IS NULL
                FROM daily_job_match_search WHERE search_key = ?
                """, Boolean.class, scope.keyPrefix() + "2026-12-11")).isTrue();

        at("2026-12-12T12:00:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(first,
                        listing("second", "2026-12-11T15:15:00Z"),
                        listing("third", "2026-12-11T15:00:00Z")), 2, 4));
        doReturn(new JobService.CatalogPage(List.of(listing("missed", "2026-12-11T14:30:00Z")), 2, 4))
                .when(provider).catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER));
        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactlyInAnyOrder("first", "second", "third", "missed");
        assertThat(jdbc.queryForObject("""
                SELECT refresh_started_at IS NOT NULL
                FROM daily_job_match_search WHERE search_key = ?
                """, Boolean.class, scope.keyPrefix() + "2026-12-12")).isTrue();
    }

    @Test
    void zeroUsablePagesRetriesOnceThenQueuesAgainstFreshPreviousCatalog() {
        at("2026-12-01T12:00:00Z");
        mockEmbeddings();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing("older", "2026-12-01T11:00:00Z")), 1, 1));
        inventory.refreshWhenDue();

        at("2026-12-02T12:00:00Z");
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(), 0, 0));
        inventory.refreshWhenDue();
        assertThat(queuedCatalogs()).isEmpty();
        at("2026-12-02T12:14:59Z");
        inventory.refreshWhenDue();
        verify(provider, times(2)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));

        at("2026-12-02T12:15:01Z");
        inventory.refreshWhenDue();
        assertThat(queuedCatalogs()).containsExactly(scope.keyPrefix() + "2026-12-01");
        inventory.refreshWhenDue();
        verify(provider, times(3)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));
        assertThat(queuedCatalogs()).hasSize(1);
    }

    @Test
    void embeddingFailureAfterAUsablePageStillPublishesAndQueues() {
        at("2026-12-12T12:15:00Z");
        mockEmbeddings();
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(
                List.of(listing("usable", "2026-12-12T11:00:00Z")), 2, 2));
        var rejected = listing("unembedded", "2026-12-12T10:00:00Z").put("description", "Synthetic timeout");
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(rejected), 2, 2));
        doThrow(new com.job_search.fair_path.exceptions.AiServiceException(504,
                UUID.randomUUID().toString(), "AI_TIMED_OUT", true))
                .when(ai).jobs(eq(List.of("Synthetic timeout")));

        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactly("usable");
        assertThat(queuedCatalogs()).containsExactly(scope.keyPrefix() + "2026-12-12");
    }

    @Test
    void missedRefreshCatchesUpAfterSevenAndDoesNotQueueFromAnExpiredFallback() {
        at("2026-12-01T12:00:00Z");
        mockEmbeddings();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(
                List.of(listing("old", "2026-12-01T11:00:00Z")), 1, 1));
        inventory.refreshWhenDue();

        at("2026-12-03T11:55:00Z");
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(), 0, 0));
        inventory.refreshWhenDue();
        verify(provider, times(1)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));

        at("2026-12-03T14:00:00Z");
        inventory.refreshWhenDue();
        assertThat(queuedCatalogs()).isEmpty();

        at("2026-12-03T14:15:01Z");
        inventory.refreshWhenDue();
        assertThat(queuedCatalogs()).isEmpty();
        inventory.refreshWhenDue();
        verify(provider, times(3)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));
        assertThat(catalogJobs()).containsExactly("old");
    }

    @Test
    void refreshDoesNotStartAtTheCatalogDeadline() {
        at("2026-12-12T16:00:00Z");
        subscribe();

        inventory.refreshWhenDue();

        verifyNoInteractions(provider);
        assertThat(queuedCatalogs()).isEmpty();
    }

    @Test
    void inFlightRefreshCanPublishAfterTheDeadlineWithoutQueuingADigest() {
        at("2026-12-12T15:59:00Z");
        mockEmbeddings();
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenAnswer(call -> {
            at("2026-12-12T16:00:01Z");
            return new JobService.CatalogPage(List.of(listing("late", "2026-12-12T15:00:00Z")), 1, 1);
        });

        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactly("late");
        assertThat(jdbc.queryForObject("""
                SELECT refresh_done AND refreshed_at > 'epoch' FROM daily_job_match_search WHERE search_key = ?
                """, Boolean.class, scope.keyPrefix() + "2026-12-12")).isTrue();
        assertThat(queuedCatalogs()).isEmpty();
    }

    @Test
    void fallbackRetryThatFinishesAfterTheDeadlineDoesNotQueueADigest() {
        at("2026-12-11T12:00:00Z");
        mockEmbeddings();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(
                List.of(listing("previous", "2026-12-11T11:00:00Z")), 1, 1));
        inventory.refreshWhenDue();

        at("2026-12-12T15:40:00Z");
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(), 0, 0));
        inventory.refreshWhenDue();

        at("2026-12-12T15:56:00Z");
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenAnswer(call -> {
            at("2026-12-12T16:00:01Z");
            return new JobService.CatalogPage(List.of(), 0, 0);
        });
        inventory.refreshWhenDue();

        assertThat(catalogJobs()).containsExactly("previous");
        assertThat(jdbc.queryForObject("""
                SELECT refresh_done FROM daily_job_match_search WHERE search_key = ?
                """, Boolean.class, scope.keyPrefix() + "2026-12-12")).isTrue();
        assertThat(queuedCatalogs()).isEmpty();
    }

    @Test
    void failedQueueInsertRollsBackPublicationAndKeepsStagedPagesForRecovery() {
        at("2026-12-01T12:00:00Z");
        mockEmbeddings();
        subscribe();
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER)))
                .thenReturn(new JobService.CatalogPage(List.of(listing("staged", "2026-12-01T11:00:00Z")), 1, 1));
        jdbc.execute("ALTER TABLE daily_job_match_delivery ADD CONSTRAINT test_queue_failure CHECK (catalog_key IS NULL)");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(inventory::refreshWhenDue)
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(catalogJobs()).isEmpty();
            assertThat(queuedCatalogs()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_job_match_search WHERE refresh_done",
                    Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_job_match_catalog_stage", Integer.class))
                    .isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE daily_job_match_delivery DROP CONSTRAINT test_queue_failure");
        }

        at("2026-12-01T12:10:01Z");
        inventory.refreshWhenDue();
        assertThat(catalogJobs()).containsExactly("staged");
        assertThat(queuedCatalogs()).containsExactly(scope.keyPrefix() + "2026-12-01");
        verify(provider, times(1)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));
    }

    @Test
    void digestWarnsOnlyForPostingsMoreThanSevenDaysOld() throws Exception {
        at("2026-12-12T12:00:00Z");
        var message = new jakarta.mail.internet.MimeMessage((jakarta.mail.Session) null);
        when(mail.createMimeMessage()).thenReturn(message);
        email.sendDailyJobMatchDigest("test@example.invalid", "Test", "https://example.invalid/dashboard/settings",
                List.of(
                    new DailyMatchInventory.Match("fresh", "Fresh", "Company", "City",
                        "https://example.invalid/fresh", null, null, 90, clock.instant().minus(java.time.Duration.ofDays(6))),
                    new DailyMatchInventory.Match("old", "Old", "Company", "City",
                        "https://example.invalid/old", null, null, 90, clock.instant().minus(java.time.Duration.ofDays(8)))));
        message.saveChanges();

        assertThat(message.getContent().toString()).contains("Posted more than 7 days ago")
                .containsOnlyOnce("confirm it is still open");
        verify(mail).send(message);
    }

    @Test
    void refreshCancellationBlocksRetryAfterAnInFlightSmtpFailure() throws Exception {
        at("2026-12-12T12:00:00Z");
        mockEmbeddings();
        subscribe();
        var job = listing("job", "2026-12-12T11:00:00Z").put("salary_min", 100000);
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(job), 1, 1));
        inventory.refreshWhenDue();
        jdbc.update("UPDATE daily_job_match_delivery SET status = 'CANCELED' WHERE kind = 'IMMEDIATE'");
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.resume("resume.pdf")).thenReturn(
                new DailyMatchAiClient.ResumeVector(UUID.randomUUID(), "test", vector));
        when(compatibility.compare(any(), eq("job"), eq("resume.pdf"), anyString()))
                .thenReturn(new JobComparisonClient.Result(91, List.of(), List.of(), "", List.of(), 90, 92, "Test."));
        when(mail.createMimeMessage()).thenReturn(new jakarta.mail.internet.MimeMessage((jakarta.mail.Session) null));
        doAnswer(call -> {
            queue.cancelForRefresh(java.time.LocalDate.parse("2026-12-12"));
            throw new org.springframework.mail.MailAuthenticationException(
                    new jakarta.mail.AuthenticationFailedException("454 Temporary authentication failure"));
        }).when(mail).send(any(jakarta.mail.internet.MimeMessage.class));

        service.deliverPending();

        assertThat(jdbc.queryForObject("""
                SELECT status FROM daily_job_match_delivery WHERE kind = 'SCHEDULED'
                """, String.class)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("""
                SELECT handoff_started AND retry_blocked FROM daily_job_match_delivery WHERE kind = 'SCHEDULED'
                """, Boolean.class)).isTrue();
    }

    private void mockEmbeddings() {
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.jobs(anyList())).thenAnswer(call -> {
            List<String> descriptions = call.getArgument(0);
            return new DailyMatchAiClient.JobVectors(UUID.randomUUID(), "test",
                    Collections.nCopies(descriptions.size(), vector));
        });
    }

    private void subscribe() {
        var user = new User("Test", "User", "catalog-user", "catalog@example.invalid", "unused");
        user.setEnabled(true);
        user = users.saveAndFlush(user);
        var resume = new Resume();
        resume.setUserId(user.getId());
        resume.setS3Bucket("test");
        resume.setS3Key("resume.pdf");
        resume.setFileName("resume.pdf");
        resume.setStatus(Resume.Status.ACTIVE);
        resumes.saveAndFlush(resume);
        service.saveCriteria(user.getId(), new DailyMatchCriteria("$60k+", "", null));
        service.setEnabled(user.getId(), true);
    }

    private List<String> queuedCatalogs() {
        return jdbc.queryForList("SELECT catalog_key FROM daily_job_match_delivery WHERE kind = 'SCHEDULED'",
                String.class);
    }

    private String scheduledStatus() {
        return jdbc.queryForObject("SELECT status FROM daily_job_match_delivery WHERE kind = 'SCHEDULED'", String.class);
    }

    private List<String> catalogJobs() {
        return jdbc.queryForList("SELECT job_id FROM daily_job_match_inventory", String.class);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode listing(String id, String postedAt) {
        return json.createObjectNode().put("id", id).put("title", SOFTWARE_ENGINEER)
                .put("description", "Build APIs").put("redirect_url", "https://example.invalid/" + id)
                .put("created", postedAt);
    }

    private void at(String instant) {
        clock.advance(java.time.Duration.between(clock.instant(), java.time.Instant.parse(instant)));
    }

    @Test
    void ranksFreshListingsAndDoesNotEmailAnAlreadySentJobFromFallback() throws Exception {
        at("2026-12-02T13:00:00Z");
        var user = new User("Test", "User", "inventory-test", "inventory@example.invalid", "unused");
        user.setEnabled(true);
        user = users.saveAndFlush(user);
        var criteria = new DailyMatchCriteria("$80k+", "", null);
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.resume("resume.pdf")).thenReturn(
                new DailyMatchAiClient.ResumeVector(UUID.randomUUID(), "test", vector));
        var listing = json.readTree("""
                {"id":"job-1","title":"Backend Engineer","description":"Build and maintain APIs",
                 "company":{"display_name":"Test Company"},"location":{"display_name":"New York"},
                 "salary_min":100000,"latitude":40.75,"longitude":-73.99,"redirect_url":"https://example.invalid/job-1","created":"2026-11-29T12:00:00Z"}
                """);
        when(provider.catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(listing), 3, 3));
        when(provider.catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER))).thenReturn(new JobService.CatalogPage(List.of(listing), 3, 3));
        when(ai.jobs(anyList())).thenReturn(new DailyMatchAiClient.JobVectors(UUID.randomUUID(), "test", List.of(vector)));
        when(compatibility.compare(any(), eq("job-1"), eq("resume.pdf"), anyString()))
                .thenReturn(new JobComparisonClient.Result(91, List.of(), List.of(), "", List.of(), 90, 92, "Test."));

        inventory.refreshCatalog();
        verify(provider).catalogPage(eq(2), anyInt(), eq(SOFTWARE_ENGINEER));
        verify(provider, never()).catalogPage(eq(3), anyInt(), eq(SOFTWARE_ENGINEER));
        verify(ai, times(1)).jobs(anyList());
        String catalogKey = jdbc.queryForObject("SELECT search_key FROM daily_job_match_search", String.class);
        var firstRun = inventory.rank(user.getId(), "resume.pdf", criteria, catalogKey);
        assertThat(firstRun.orElseThrow()).extracting(DailyMatchInventory.Match::id).containsExactly("job-1");

        aiService.stubFor(get(urlPathEqualTo("/geocode"))
                .withQueryParam("name", equalTo("10001")).withQueryParam("countryCode", equalTo("US"))
                .willReturn(okJson("{\"results\":[{\"latitude\":40.75,\"longitude\":-73.99}]}")));
        aiService.stubFor(get(urlPathEqualTo("/geocode")).withQueryParam("name", equalTo("90001"))
                .willReturn(okJson("{\"results\":[{\"latitude\":33.97,\"longitude\":-118.25}]}")));
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("", "10001", 25), catalogKey)
                .orElseThrow()).hasSize(1);
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("", "90001", 25), catalogKey)
                .orElseThrow()).isEmpty();
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("$140k+", "", null), catalogKey)
                .orElseThrow()).isEmpty();

        clock.advance(java.time.Duration.ofHours(24));
        doThrow(new ResourceAccessException("synthetic outage"))
                .when(provider).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));
        inventory.refreshCatalog();
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria, catalogKey).orElseThrow()).hasSize(1);
        verify(provider, times(3)).catalogPage(eq(1), anyInt(), eq(SOFTWARE_ENGINEER));

        jdbc.update("INSERT INTO daily_job_match_emailed_job (user_id, job_id) VALUES (?, ?)", user.getId(), "job-1");
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria, catalogKey).orElseThrow()).isEmpty();
        clock.advance(java.time.Duration.ofHours(25));
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria, catalogKey)).isEmpty();
    }
}
