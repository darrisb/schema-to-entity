package com.example.dynamicmeta.dashboard;

import java.util.List;

/** The problems found while validating a dashboard spec, in discovery order. */
public record DashboardValidationResult(List<String> errors, List<String> missingLinks) {

    public DashboardValidationResult(List<String> errors) {
        this(errors, List.of());
    }

    public DashboardValidationResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
        missingLinks = missingLinks == null ? List.of() : List.copyOf(missingLinks);
    }

    public static DashboardValidationResult ok() {
        return new DashboardValidationResult(List.of());
    }

    /** True when the spec had no problems at all. */
    public boolean isValid() {
        return errors.isEmpty();
    }
}
