package com.job_search.fair_path.services;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class DailyCatalogScope {
    final String location;
    final int radiusMiles;
    final int maxDaysOld;
    final List<String> titleKeywords;
    private final List<String> titlePhrases;

    DailyCatalogScope(@Value("${fairpath.daily-job-match.catalog-location}") String location,
            @Value("${fairpath.daily-job-match.catalog-radius-miles}") int radiusMiles,
            @Value("${fairpath.daily-job-match.catalog-max-days-old}") int maxDaysOld,
            @Value("${fairpath.daily-job-match.catalog-title-keywords}") String titleKeywords) {
        this.location = location.strip();
        this.titleKeywords = Arrays.stream(titleKeywords.split(",")).map(String::strip)
                .filter(keyword -> !normalizeTitle(keyword).isEmpty()).distinct().toList();
        this.titlePhrases = this.titleKeywords.stream().map(DailyCatalogScope::normalizeTitle).distinct().toList();
        if (this.location.isEmpty() || radiusMiles <= 0 || maxDaysOld <= 0 || this.titleKeywords.isEmpty()) {
            throw new IllegalArgumentException("Daily Job Match catalog scope requires a location, radius, age and title keywords");
        }
        this.radiusMiles = radiusMiles;
        this.maxDaysOld = maxDaysOld;
    }

    String keyPrefix() {
        var sortedTitles = titleKeywords.stream().map(keyword -> keyword.toLowerCase(Locale.ROOT))
                .distinct().sorted().toList();
        String scope = location.toLowerCase(Locale.ROOT) + "\n" + radiusMiles + "\n" + maxDaysOld
                + "\n" + String.join("\n", sortedTitles);
        return "us-catalog:" + UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)) + ":";
    }

    boolean matchesTitle(String title) {
        String padded = " " + normalizeTitle(title) + " ";
        return titlePhrases.stream().anyMatch(phrase -> padded.contains(" " + phrase + " "));
    }

    private static String normalizeTitle(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip()
                .replaceAll("\\b(front|back) end\\b", "$1end")
                .replaceAll("\\bfullstack\\b", "full stack");
    }
}
