package com.job_search.fair_path.config;

import java.net.http.HttpClient;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.job_search.fair_path.services.AiServiceErrors;

/**
 * The shared AI-service transport. It owns the base URL, the X-Internal-Token
 * header and the timeouts; each feature puts a thin client on top
 * (ResumeAnalysisAiClient now, JobMatchAiClient in Phase 2).
 *
 * read-timeout limits the whole call (connect, headers and body), not one read: the sweep's
 * thresholds are sized from it, so a call must not be able to outlast it.
 *
 * Its default status handler turns any error response into an
 * AiServiceException through the same decoder for every feature.
 */
@Configuration
@EnableConfigurationProperties(AiServiceProperties.class)
public class AiServiceClientConfiguration {

    public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

    @Bean
    public RestClient aiServiceRestClient(RestClient.Builder builder, AiServiceProperties properties,
            ObjectMapper objectMapper) {
        Assert.hasText(properties.baseUrl(), "fairpath.ai-service.base-url (FAIRPATH_AI_SERVICE_URL) must be set");
        Assert.hasText(properties.internalToken(),
                "fairpath.ai-service.internal-token (FAIRPATH_AI_INTERNAL_TOKEN) must be set");

        Assert.isTrue(properties.maxErrorBodyBytes() > 0, "fairpath.ai-service.max-error-body-bytes must be positive");

        // HTTP/1.1: the AI service speaks nothing newer, so don't offer an upgrade on every call.
        HttpClient httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout()).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());

        return builder
                .baseUrl(properties.baseUrl())
                .defaultHeader(INTERNAL_TOKEN_HEADER, properties.internalToken())
                .requestFactory(requestFactory)
                .requestInterceptor(new BodyTimeoutInterceptor(properties.readTimeout()))
                .defaultStatusHandler(HttpStatusCode::isError,
                        (request, response) -> {
                            throw AiServiceErrors.decode(response, objectMapper, properties.maxErrorBodyBytes());
                        })
                .build();
    }

}
