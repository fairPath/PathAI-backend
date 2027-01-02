package com.job_search.fair_path.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.job_search.fair_path.exceptions.ComparisonFailure;
import com.job_search.fair_path.services.AiServiceErrors;
import com.job_search.fair_path.services.JobComparisonClient;

/** read-timeout limits the whole call over a real socket: the sweep's thresholds are sized from it. */
class AiServiceClientTimeoutTest {
    private static final Duration LIMIT = Duration.ofSeconds(1);
    private static final int RESPONSE_MILLIS = 4_000;

    private final UUID id = UUID.randomUUID();
    private final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());

    @BeforeEach
    void start() {
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    private ComparisonFailure failedCall(String baseUrl) {
        var properties = new AiServiceProperties(baseUrl, "token", LIMIT, LIMIT, Duration.ZERO, 8192);
        var mapper = new ObjectMapper();
        var client = new JobComparisonClient(mapper,
                new AiServiceClientConfiguration().aiServiceRestClient(RestClient.builder(), properties, mapper));
        return catchThrowableOfType(ComparisonFailure.class, () -> client.compare(id, "job", "resume.pdf", "Java"));
    }

    private void assertTimesOutAtTheLimit(ResponseDefinitionBuilder response) {
        server.stubFor(post("/job-comparison").willReturn(response));
        long started = System.nanoTime();

        var failure = failedCall(server.baseUrl());

        assertThat(failure).isNotNull();
        assertThat(failure.errorCode()).isEqualTo("ANALYSIS_TIMED_OUT");
        assertThat(AiServiceErrors.isUnreachable(failure)).as("a timeout is never retried").isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(RESPONSE_MILLIS - 1_000));
    }

    @Test
    void aResponseThatKeepsArrivingInPiecesIsCutOffAtTheLimit() {
        // A piece every 400 ms: no single read waits as long as the limit, but the whole call does.
        assertTimesOutAtTheLimit(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"correlation_id":"%s","match_score":80,"matched_skills":["Java"],"missing_skills":[],
                         "relevant_experience":"Experience","other_gaps":[],"skill_match_score":90,
                         "experience_match_score":70,"resume_advice":"Highlight your projects."}
                        """.formatted(id))
                .withChunkedDribbleDelay(10, RESPONSE_MILLIS));
    }

    @Test
    void aServiceThatNeverStartsAnsweringIsCutOffAtTheLimit() {
        assertTimesOutAtTheLimit(aResponse().withStatus(200).withFixedDelay(RESPONSE_MILLIS));
    }

    @Test
    void aRefusedConnectionStillCountsAsUnreachable() throws Exception {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }

        var failure = failedCall("http://localhost:" + closedPort);

        assertThat(failure).isNotNull();
        assertThat(AiServiceErrors.isUnreachable(failure)).as("retried once").isTrue();
        assertThat(failure.errorCode()).isEqualTo("INTERNAL_ERROR");
    }
}
