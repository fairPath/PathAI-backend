package com.job_search.fair_path.services;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
record DailyMatchEmbeddingSettings(String model, int dimensions, int maxInputChars) {
    DailyMatchEmbeddingSettings(
            @Value("${fairpath.daily-job-match.embedding-model}") String model,
            @Value("${fairpath.daily-job-match.embedding-dimensions}") int dimensions,
            @Value("${fairpath.daily-job-match.embedding-max-input-chars}") int maxInputChars) {
        if (model.isBlank() || dimensions < 1 || maxInputChars < 1) {
            throw new IllegalArgumentException("Daily Job Match requires a model and positive embedding limits");
        }
        this.model = model.strip();
        this.dimensions = dimensions;
        this.maxInputChars = maxInputChars;
    }
}
