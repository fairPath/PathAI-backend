package com.job_search.fair_path.services;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record DailyMatchCriteria(String salary, String location, Integer radiusMiles) {
    private static final List<String> SALARIES =
            List.of("", "$40k+", "$60k+", "$80k+", "$100k+", "$120k+", "$140k+", "$160k+", "$180k+");

    DailyMatchCriteria validated() {
        String pay = normalized(salary);
        String place = normalized(location);
        if (pay.isEmpty() && place.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter at least one Daily Job Match preference");
        }
        if (!SALARIES.contains(pay) || place.length() > 150
                || (place.isEmpty() ? radiusMiles != null :
                        radiusMiles == null || !List.of(5, 10, 25, 50, 100).contains(radiusMiles))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter valid Daily Job Match filters");
        }
        return new DailyMatchCriteria(pay, place, radiusMiles);
    }

    Integer salaryMinimum() {
        return salary.isEmpty() ? null : Integer.parseInt(salary.substring(1, salary.length() - 2)) * 1000;
    }

    private static String normalized(String value) {
        return value == null ? "" : value.strip();
    }
}
