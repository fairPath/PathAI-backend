package com.job_search.fair_path.services;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.job_search.fair_path.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class DailyMatchAiClientTest extends IntegrationTestBase {
    @Autowired DailyMatchAiClient client;
    @Autowired DailyMatchEmbeddingSettings settings;

    @Test
    void sendsTheSameSpringEmbeddingSettingsToBothEndpoints() {
        String vector = "[1.0" + ",0.0".repeat(settings.dimensions() - 1) + "]";
        stubEmbeddingEndpoint("/daily-job-match/resume", "\"embedding\":" + vector);
        stubEmbeddingEndpoint("/daily-job-match/embeddings", "\"embeddings\":[" + vector + "]");

        assertThat(client.resume("resume.pdf").model()).isEqualTo(settings.model());
        assertThat(client.jobs(List.of("Build APIs")).model()).isEqualTo(settings.model());
    }

    private void stubEmbeddingEndpoint(String path, String vectors) {
        aiService.stubFor(post(urlPathEqualTo(path))
                .withHeader("X-Internal-Token", equalTo(AI_SERVICE_TOKEN))
                .withRequestBody(matchingJsonPath("$.model", equalTo(settings.model())))
                .withRequestBody(matchingJsonPath("$.dimensions", equalTo(Integer.toString(settings.dimensions()))))
                .withRequestBody(matchingJsonPath("$.max_input_chars", equalTo(Integer.toString(settings.maxInputChars()))))
                .willReturn(okJson("""
                        {
                          "correlation_id": "{{jsonPath request.body '$.correlation_id'}}",
                          "model": "{{jsonPath request.body '$.model'}}",
                          %s
                        }
                        """.formatted(vectors)).withTransformers("response-template")));
    }
}
