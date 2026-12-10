package com.job_search.fair_path.services;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class DailyMatchAiClient {
    private final RestClient client;
    private final AiRequestExecution execution;
    private final DailyMatchEmbeddingSettings settings;

    DailyMatchAiClient(@Qualifier("aiServiceRestClient") RestClient client, AiRequestExecution execution,
            DailyMatchEmbeddingSettings settings) {
        this.client = client;
        this.execution = execution;
        this.settings = settings;
    }

    ResumeVector resume(String s3Key) {
        var id = UUID.randomUUID();
        var response = execution.call(id, () -> client.post().uri("/daily-job-match/resume")
                .body(Map.of("correlation_id", id, "s3_key", s3Key, "model", settings.model(),
                        "dimensions", settings.dimensions(), "max_input_chars", settings.maxInputChars()))
                .retrieve().body(ResumeVector.class));
        if (response == null || !id.equals(response.correlationId()) || response.model() == null) {
            throw new IllegalStateException("Invalid daily match résumé response");
        }
        return response;
    }

    JobVectors jobs(List<String> descriptions) {
        var id = UUID.randomUUID();
        var response = execution.call(id, () -> client.post().uri("/daily-job-match/embeddings")
                .body(Map.of("correlation_id", id, "descriptions", descriptions, "model", settings.model(),
                        "dimensions", settings.dimensions(), "max_input_chars", settings.maxInputChars()))
                .retrieve().body(JobVectors.class));
        if (response == null || !id.equals(response.correlationId()) || response.model() == null
                || response.embeddings() == null || response.embeddings().size() != descriptions.size()) {
            throw new IllegalStateException("Invalid daily match embeddings response");
        }
        return response;
    }

    static String vector(List<Double> values, int dimensions) {
        if (values == null || values.size() != dimensions || values.stream().anyMatch(v -> v == null || !Double.isFinite(v))
                || values.stream().allMatch(v -> v == 0)) {
            throw new IllegalStateException("Invalid daily match embedding");
        }
        return values.toString();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResumeVector(@JsonProperty("correlation_id") UUID correlationId, String model,
            List<Double> embedding) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record JobVectors(@JsonProperty("correlation_id") UUID correlationId, String model,
            List<List<Double>> embeddings) {}
}
