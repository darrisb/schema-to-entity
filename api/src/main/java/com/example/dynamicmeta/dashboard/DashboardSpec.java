package com.example.dynamicmeta.dashboard;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A dashboard description: a title plus the widgets that make it up. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DashboardSpec(String title, List<DashboardWidget> widgets) {

    public DashboardSpec {
        widgets = widgets == null ? List.of() : List.copyOf(widgets);
    }
}
