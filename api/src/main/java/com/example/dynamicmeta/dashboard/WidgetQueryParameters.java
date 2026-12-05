package com.example.dynamicmeta.dashboard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns one dashboard widget into the parameter map the read-only data API
 * endpoints receive, so a spec can be validated with the very parsers the
 * HTTP endpoints use.
 * <p>
 * {@code group} and {@code metric} are comma-joined into one value exactly
 * like the aggregate endpoint receives them, {@code fields} the same way for
 * tables, every filter keeps its {@code prefix.column} key with the raw
 * value, and {@code sort} and {@code limit} pass through as single values.
 * Empty widget lists are omitted, so the parsers see only parameters a
 * caller could actually have sent.
 */
public final class WidgetQueryParameters {

    private WidgetQueryParameters() {
    }

    /** Builds the query parameters for one widget against its entity. */
    public static Map<String, List<String>> toParameters(DashboardWidget widget) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        if (!widget.groupBy().isEmpty()) {
            parameters.put("group", List.of(String.join(",", widget.groupBy())));
        }
        if (!widget.metrics().isEmpty()) {
            parameters.put("metric", List.of(String.join(",", widget.metrics())));
        }
        widget.filters().forEach((name, value) -> parameters.put(name, List.of(value)));
        if (!widget.fields().isEmpty()) {
            parameters.put("fields", List.of(String.join(",", widget.fields())));
        }
        if (widget.sort() != null && !widget.sort().isBlank()) {
            parameters.put("sort", List.of(widget.sort()));
        }
        if (widget.limit() != null) {
            parameters.put("limit", List.of(String.valueOf(widget.limit())));
        }
        return parameters;
    }
}
