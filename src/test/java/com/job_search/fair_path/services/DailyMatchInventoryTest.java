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
import com.job_search.fair_path.repository.UserRepository;
import com.job_search.fair_path.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.ResourceAccessException;

class DailyMatchInventoryTest extends IntegrationTestBase {
    @Autowired DailyMatchInventory inventory;
    @Autowired DailyCatalogScope scope;
    @Autowired UserRepository users;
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
    }

    @Test
    void incrementalRefreshCarriesEligibleJobsForwardEvenAfterTheFullRefreshInterval() {
        at("2026-12-02T12:00:00Z");
        var old = listing("older", "2026-11-27T12:00:00Z");
        var expiring = listing("expiring", "2026-11-27T12:00:00Z");
        expiring.put("expires_at", "2026-12-03T11:00:00Z");
        var newest = listing("new", "2026-12-03T11:00:00Z");
        var vector = new java.util.ArrayList<>(Collections.nCopies(1536, 0.0));
        vector.set(0, 1.0);
        when(ai.jobs(anyList())).thenAnswer(call -> {
            List<String> descriptions = call.getArgument(0);
            return new DailyMatchAiClient.JobVectors(UUID.randomUUID(), "test",
                    Collections.nCopies(descriptions.size(), vector));
        });
        when(provider.catalogPage(eq(1), anyInt()))
                .thenReturn(new JobService.CatalogPage(List.of(old, expiring), 1, 2));
        inventory.refreshCatalog();

        at("2026-12-03T12:00:00Z");
        when(provider.catalogPage(eq(1), anyInt()))
                .thenReturn(new JobService.CatalogPage(List.of(newest, old), 3, 5));
        when(provider.catalogPage(eq(2), anyInt()))
                .thenReturn(new JobService.CatalogPage(List.of(listing("older-2", "2026-12-02T11:59:59Z"),
                        listing("older-3", "2026-12-02T11:59:58Z"),
                        listing("after-stop", "2026-12-02T11:59:57Z")), 3, 5));
        inventory.refreshCatalog();
        verify(provider, never()).catalogPage(eq(3), anyInt());
        assertThat(catalogJobs("2026-12-03")).containsExactlyInAnyOrder("new", "older", "older-2", "older-3");
        verify(ai, times(3)).jobs(anyList());
        assertThat(jdbc.queryForList("SELECT job_id FROM daily_job_match_inventory", String.class))
                .doesNotContain("expiring");

        at("2026-12-10T12:00:00Z");
        when(provider.catalogPage(eq(1), anyInt()))
                .thenReturn(new JobService.CatalogPage(List.of(newest), 1, 1));
        inventory.refreshCatalog();
        assertThat(catalogJobs("2026-12-10")).containsExactlyInAnyOrder("new", "older-2", "older-3");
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
        when(provider.catalogPage(eq(1), anyInt()))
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

    private List<String> catalogJobs(String date) {
        return jdbc.queryForList("""
                SELECT job_id FROM daily_job_match_search_listing WHERE search_key = ?
                """, String.class, scope.keyPrefix() + date);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode listing(String id, String postedAt) {
        return json.createObjectNode().put("id", id).put("title", "Engineer")
                .put("description", "Build APIs").put("redirect_url", "https://example.invalid/" + id)
                .put("created", postedAt);
    }

    private void at(String instant) {
        clock.advance(java.time.Duration.between(clock.instant(), java.time.Instant.parse(instant)));
    }

    @Test
    void ranksFreshListingsAndDoesNotEmailAnAlreadySentJobFromFallback() throws Exception {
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
        when(provider.catalogPage(eq(1), anyInt())).thenReturn(new JobService.CatalogPage(List.of(listing), 3, 3));
        when(provider.catalogPage(eq(2), anyInt())).thenReturn(new JobService.CatalogPage(List.of(listing), 3, 3));
        when(ai.jobs(anyList())).thenReturn(new DailyMatchAiClient.JobVectors(UUID.randomUUID(), "test", List.of(vector)));
        when(compatibility.compare(any(), eq("job-1"), eq("resume.pdf"), anyString()))
                .thenReturn(new JobComparisonClient.Result(91, List.of(), List.of(), "", List.of(), 90, 92, "Test."));

        inventory.refreshCatalog();
        verify(provider).catalogPage(eq(2), anyInt());
        verify(provider, never()).catalogPage(eq(3), anyInt());
        verify(ai, times(1)).jobs(anyList());
        var firstRun = inventory.rank(user.getId(), "resume.pdf", criteria);
        assertThat(firstRun.orElseThrow()).extracting(DailyMatchInventory.Match::id).containsExactly("job-1");

        aiService.stubFor(get(urlPathEqualTo("/geocode"))
                .withQueryParam("name", equalTo("10001")).withQueryParam("countryCode", equalTo("US"))
                .willReturn(okJson("{\"results\":[{\"latitude\":40.75,\"longitude\":-73.99}]}")));
        aiService.stubFor(get(urlPathEqualTo("/geocode")).withQueryParam("name", equalTo("90001"))
                .willReturn(okJson("{\"results\":[{\"latitude\":33.97,\"longitude\":-118.25}]}")));
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("", "10001", 25))
                .orElseThrow()).hasSize(1);
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("", "90001", 25))
                .orElseThrow()).isEmpty();
        assertThat(inventory.rank(user.getId(), "resume.pdf", new DailyMatchCriteria("$140k+", "", null))
                .orElseThrow()).isEmpty();

        clock.advance(java.time.Duration.ofHours(24));
        doThrow(new ResourceAccessException("synthetic outage"))
                .when(provider).catalogPage(eq(1), anyInt());
        org.junit.jupiter.api.Assertions.assertThrows(ResourceAccessException.class, inventory::refreshCatalog);
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria).orElseThrow()).hasSize(1);
        verify(provider, times(3)).catalogPage(eq(1), anyInt());

        jdbc.update("INSERT INTO daily_job_match_emailed_job (user_id, job_id) VALUES (?, ?)", user.getId(), "job-1");
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria)).isEmpty();
        clock.advance(java.time.Duration.ofHours(25));
        assertThat(inventory.rank(user.getId(), "resume.pdf", criteria)).isEmpty();
    }
}
