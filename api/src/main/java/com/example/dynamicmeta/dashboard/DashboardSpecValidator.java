package com.example.dynamicmeta.dashboard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Checks the shape of a dashboard spec: which fields a widget of each type
 * must and must not have, and simple bounds. This runs before any schema
 * lookup, and collects every problem instead of stopping at the first, so the
 * messages can be sent back to the LLM. Schema-level checks (entities,
 * columns, output names against the real aggregate endpoint) happen later.
 */
public final class DashboardSpecValidator {

    private static final int MAX_TITLE_LENGTH = 120;
    private static final int MAX_WIDGETS = 8;
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_-]{1,32}");
    private static final int MAX_METRIC_OUTPUTS = 5;
    private static final int MAX_FIELDS = 12;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_FILTERS = 10;

    private DashboardSpecValidator() {
    }

    /** Validates a spec's structure and returns every problem found. */
    public static DashboardValidationResult validateStructure(DashboardSpec spec) {
        if (spec == null) {
            return new DashboardValidationResult(List.of("spec is missing"));
        }
        List<String> errors = new ArrayList<>();
        validateTitle(spec.title(), errors);
        List<DashboardWidget> widgets = spec.widgets();
        if (widgets.isEmpty()) {
            errors.add("spec must have at least one widget");
        } else if (widgets.size() > MAX_WIDGETS) {
            errors.add("spec must have at most " + MAX_WIDGETS + " widgets, found " + widgets.size());
        }
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < widgets.size(); i++) {
            DashboardWidget widget = widgets.get(i);
            String prefix = prefix(widget, i);
            validateId(widget, prefix, seenIds, errors);
            validateWidget(widget, prefix, errors);
        }
        return new DashboardValidationResult(errors);
    }

    private static void validateTitle(String title, List<String> errors) {
        if (title == null || title.isBlank()) {
            errors.add("spec: title is required");
        } else if (title.length() > MAX_TITLE_LENGTH) {
            errors.add("spec: title must be at most " + MAX_TITLE_LENGTH + " characters, found " + title.length());
        }
    }

    private static String prefix(DashboardWidget widget, int index) {
        if (widget.id() != null && ID_PATTERN.matcher(widget.id()).matches()) {
            return widget.id();
        }
        return "widget " + (index + 1);
    }

    private static void validateId(DashboardWidget widget, String prefix, Set<String> seenIds,
            List<String> errors) {
        String id = widget.id();
        if (id == null || id.isBlank()) {
            errors.add(prefix + ": id is required");
            return;
        }
        if (!ID_PATTERN.matcher(id).matches()) {
            errors.add(prefix + ": id must match [a-z0-9_-]{1,32}, found '" + id + "'");
            return;
        }
        if (!seenIds.add(id)) {
            errors.add(prefix + ": id '" + id + "' is used more than once");
        }
    }

    private static void validateWidget(DashboardWidget widget, String prefix, List<String> errors) {
        validateType(widget.type(), prefix, errors);
        validateWidgetTitle(widget.title(), prefix, errors);
        validateFormat(widget.format(), prefix, errors);
        validateLimit(widget.limit(), prefix, errors);
        if (widget.filters().size() > MAX_FILTERS) {
            errors.add(prefix + ": at most " + MAX_FILTERS + " filters are allowed, found "
                    + widget.filters().size());
        }
        switch (widget.type() == null ? "" : widget.type()) {
            case DashboardWidget.TYPE_KPI -> validateKpi(widget, prefix, errors);
            case DashboardWidget.TYPE_BAR_CHART -> validateBarChart(widget, prefix, errors);
            case DashboardWidget.TYPE_LINE_CHART -> validateLineChart(widget, prefix, errors);
            case DashboardWidget.TYPE_TABLE -> validateTable(widget, prefix, errors);
            default -> {
                // Unknown type already reported; nothing else to check.
            }
        }
    }

    private static void validateType(String type, String prefix, List<String> errors) {
        boolean known = DashboardWidget.TYPE_KPI.equals(type)
                || DashboardWidget.TYPE_BAR_CHART.equals(type)
                || DashboardWidget.TYPE_LINE_CHART.equals(type)
                || DashboardWidget.TYPE_TABLE.equals(type);
        if (!known) {
            errors.add(prefix + ": type must be one of " + DashboardWidget.TYPE_KPI + ", "
                    + DashboardWidget.TYPE_BAR_CHART + ", " + DashboardWidget.TYPE_LINE_CHART + ", "
                    + DashboardWidget.TYPE_TABLE + ", found '" + type + "'");
        }
    }

    private static void validateWidgetTitle(String title, String prefix, List<String> errors) {
        if (title == null || title.isBlank()) {
            errors.add(prefix + ": title is required");
        } else if (title.length() > MAX_TITLE_LENGTH) {
            errors.add(prefix + ": title must be at most " + MAX_TITLE_LENGTH + " characters, found "
                    + title.length());
        }
    }

    private static void validateFormat(String format, String prefix, List<String> errors) {
        if (format == null) {
            return;
        }
        boolean known = DashboardWidget.FORMAT_NUMBER.equals(format)
                || DashboardWidget.FORMAT_CURRENCY.equals(format)
                || DashboardWidget.FORMAT_PERCENT.equals(format);
        if (!known) {
            errors.add(prefix + ": format must be one of " + DashboardWidget.FORMAT_NUMBER + ", "
                    + DashboardWidget.FORMAT_CURRENCY + ", " + DashboardWidget.FORMAT_PERCENT
                    + ", found '" + format + "'");
        }
    }

    private static void validateLimit(Integer limit, String prefix, List<String> errors) {
        if (limit != null && (limit < 1 || limit > MAX_LIMIT)) {
            errors.add(prefix + ": limit must be between 1 and " + MAX_LIMIT + ", found " + limit);
        }
    }

    private static void validateKpi(DashboardWidget widget, String prefix, List<String> errors) {
        if (widget.metrics().isEmpty()) {
            errors.add(prefix + ": kpi needs at least one metric");
        }
        if (!widget.fields().isEmpty()) {
            errors.add(prefix + ": kpi must not have fields");
        }
        if (widget.y().size() != 1) {
            errors.add(prefix + ": kpi must have exactly one y name, found " + widget.y().size());
        }
    }

    private static void validateBarChart(DashboardWidget widget, String prefix, List<String> errors) {
        validateChart(widget, prefix, errors);
        if (widget.y().size() != 1) {
            errors.add(prefix + ": bar-chart must have exactly one y name, found " + widget.y().size());
        }
    }

    private static void validateLineChart(DashboardWidget widget, String prefix, List<String> errors) {
        validateChart(widget, prefix, errors);
        if (widget.y().isEmpty() || widget.y().size() > MAX_METRIC_OUTPUTS) {
            errors.add(prefix + ": line-chart must have between 1 and " + MAX_METRIC_OUTPUTS
                    + " y names, found " + widget.y().size());
        }
    }

    private static void validateChart(DashboardWidget widget, String prefix, List<String> errors) {
        if (widget.groupBy().isEmpty()) {
            errors.add(prefix + ": " + widget.type() + " needs at least one groupBy");
        }
        if (widget.metrics().isEmpty()) {
            errors.add(prefix + ": " + widget.type() + " needs at least one metric");
        }
        if (widget.x() == null || widget.x().isBlank()) {
            errors.add(prefix + ": " + widget.type() + " needs an x name");
        }
    }

    private static void validateTable(DashboardWidget widget, String prefix, List<String> errors) {
        if (!widget.metrics().isEmpty()) {
            errors.add(prefix + ": table must not have metrics");
        }
        if (!widget.groupBy().isEmpty()) {
            errors.add(prefix + ": table must not have groupBy");
        }
        if (widget.fields().isEmpty() || widget.fields().size() > MAX_FIELDS) {
            errors.add(prefix + ": table must have between 1 and " + MAX_FIELDS
                    + " fields, found " + widget.fields().size());
        }
    }
}
