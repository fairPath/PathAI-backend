package com.job_search.fair_path.services;

import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class DailyMatchSearchRequestTest {
    @Test
    void requestsConfiguredUsCatalogPages() {
        var templates = new java.util.ArrayList<RestTemplate>();
        var service = new JobService(new RestTemplateBuilder().additionalCustomizers(templates::add),
                null, new DailyCatalogScope("New York City", 100, 1), Duration.ofSeconds(10));
        ReflectionTestUtils.setField(service, "appId", "test-id");
        ReflectionTestUtils.setField(service, "appKey", "test-key");
        var server = MockRestServiceServer.bindTo(templates.get(1)).build();
        server.expect(once(), requestTo("https://api.adzuna.com/v1/api/jobs/us/search/3"
                + "?app_id=test-id&app_key=test-key&results_per_page=50&sort_by=date&max_days_old=1&where=New%20York%20City&distance=161"))
                .andRespond(withSuccess("{\"count\":0,\"results\":[]}", MediaType.APPLICATION_JSON));

        service.catalogPage(3, 50);
        server.verify();
    }
}
