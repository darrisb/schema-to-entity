package com.example.dynamicmeta.dashboard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/**
 * One widget of a dashboard spec. All list and map values are optional in the
 * JSON and become empty collections here; the meaning of each field depends on
 * the widget {@link #TYPE_KPI type} and is validated later, before any query
 * runs.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DashboardWidget(
        String id,
        String type,
        String title,
        String entity,
        List<String> groupBy,
        List<String> metrics,
        @JsonDeserialize(using = FilterMapDeserializer.class) Map<String, String> filters,
        List<String> fields,
        String sort,
        Integer limit,
        String x,
        List<String> y,
        String format) {

    public static final String TYPE_KPI = "kpi";
    public static final String TYPE_BAR_CHART = "bar-chart";
    public static final String TYPE_LINE_CHART = "line-chart";
    public static final String TYPE_TABLE = "table";

    public static final String FORMAT_NUMBER = "number";
    public static final String FORMAT_CURRENCY = "currency";
    public static final String FORMAT_PERCENT = "percent";

    public DashboardWidget {
        groupBy = orEmpty(groupBy);
        metrics = orEmpty(metrics);
        filters = copyOf(filters);
        fields = orEmpty(fields);
        y = orEmpty(y);
    }

    private static List<String> orEmpty(List<String> source) {
        return source == null ? List.of() : List.copyOf(source);
    }

    private static Map<String, String> copyOf(Map<String, String> source) {
        if (source == null || source.isEmpty()) return Map.of();
        Map<String, String> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(key, value == null ? "" : value));
        return Map.copyOf(copy);
    }
}
