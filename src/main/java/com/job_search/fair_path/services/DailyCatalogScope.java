package com.job_search.fair_path.services;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class DailyCatalogScope {
    final String location;
    final int radiusMiles;
    final int maxDaysOld;

    DailyCatalogScope(@Value("${fairpath.daily-job-match.catalog-location}") String location,
            @Value("${fairpath.daily-job-match.catalog-radius-miles}") int radiusMiles,
            @Value("${fairpath.daily-job-match.catalog-max-days-old}") int maxDaysOld) {
        this.location = location.strip();
        if (this.location.isEmpty() || radiusMiles <= 0 || maxDaysOld <= 0) {
            throw new IllegalArgumentException("Daily Job Match catalog scope requires a location, radius and age");
        }
        this.radiusMiles = radiusMiles;
        this.maxDaysOld = maxDaysOld;
    }

    String keyPrefix() {
        String scope = location.toLowerCase(Locale.ROOT) + "\n" + radiusMiles + "\n" + maxDaysOld;
        return "us-catalog:" + UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)) + ":";
    }
}
