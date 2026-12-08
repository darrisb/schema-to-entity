package com.example.dynamicmeta.dashboard;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A dashboard description: what the model understood from the question (the
 * optional {@link DashboardInterpretation}, null on specs from before it), a
 * title and the widgets that make it up.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DashboardSpec(
        DashboardInterpretation interpretation,
        String title,
        List<DashboardWidget> widgets) {

    public DashboardSpec {
        widgets = widgets == null ? List.of() : List.copyOf(widgets);
    }

    /**
     * Creates a spec without an interpretation: the same components as the
     * canonical constructor with {@code interpretation} left null.
     */
    public DashboardSpec(String title, List<DashboardWidget> widgets) {
        this(null, title, widgets);
    }
}
