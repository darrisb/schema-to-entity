package com.example.dynamicmeta.dashboard;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fixes two harmless, unambiguous slips models make in a dashboard spec
 * before it is validated, so a spec whose meaning is clear is not thrown
 * away over spelling:
 * <ul>
 *   <li>A metric written as its output name ({@code sum_line_total}) instead
 *   of the input form ({@code sum:line_total}) is rewritten to the input
 *   form. Only the five aggregate functions are recognised, and a token that
 *   already holds a colon, or is plain {@code count}, is left alone.</li>
 *   <li>A kpi or chart widget that also lists {@code fields} has them
 *   dropped: aggregate queries never take fields, so they can only cause an
 *   error, never change the numbers.</li>
 *   <li>A kpi without groups that sets {@code x} has it dropped: a total has
 *   no category axis.</li>
 * </ul>
 * Everything else, including every column, entity and filter, still goes
 * through the validator unchanged; the repair never adds anything.
 */
public final class DashboardSpecRepair {

    private static final Pattern OUTPUT_NAME_METRIC =
            Pattern.compile("(?i)^(count|sum|avg|min|max)_(.+)$");

    private DashboardSpecRepair() {
    }

    /** The repaired spec; the same instance when nothing needed fixing. */
    public static DashboardSpec repair(DashboardSpec spec) {
        if (spec == null) {
            return null;
        }
        boolean changed = false;
        List<DashboardWidget> widgets = new ArrayList<>(spec.widgets().size());
        for (DashboardWidget widget : spec.widgets()) {
            DashboardWidget repaired = repair(widget);
            changed |= repaired != widget;
            widgets.add(repaired);
        }
        return changed ? new DashboardSpec(spec.interpretation(), spec.title(), widgets) : spec;
    }

    private static DashboardWidget repair(DashboardWidget widget) {
        if (widget == null) {
            return null;
        }
        List<String> metrics = new ArrayList<>(widget.metrics().size());
        boolean changed = false;
        for (String metric : widget.metrics()) {
            String fixed = metricInputForm(metric);
            changed |= !fixed.equals(metric);
            metrics.add(fixed);
        }
        List<String> fields = widget.fields();
        if (isAggregateType(widget.type()) && !fields.isEmpty()) {
            fields = List.of();
            changed = true;
        }
        String x = widget.x();
        if (DashboardWidget.TYPE_KPI.equals(widget.type()) && widget.groupBy().isEmpty()
                && x != null) {
            // A kpi total has no category axis; an x there (often the metric's
            // own name) can only fail validation, never change the number.
            x = null;
            changed = true;
        }
        if (!changed) {
            return widget;
        }
        return new DashboardWidget(widget.id(), widget.type(), widget.title(),
                widget.description(), widget.entity(), widget.groupBy(), metrics,
                widget.filters(), fields, widget.sort(), widget.limit(), x, widget.y(),
                widget.format());
    }

    /** {@code sum_line_total} becomes {@code sum:line_total}; anything else is kept. */
    static String metricInputForm(String metric) {
        if (metric == null) {
            return null;
        }
        String token = metric.strip();
        if (token.contains(":") || token.equalsIgnoreCase("count")) {
            return metric;
        }
        Matcher matcher = OUTPUT_NAME_METRIC.matcher(token);
        if (!matcher.matches()) {
            return metric;
        }
        return matcher.group(1).toLowerCase(Locale.ROOT) + ":" + matcher.group(2);
    }

    private static boolean isAggregateType(String type) {
        return DashboardWidget.TYPE_KPI.equals(type)
                || DashboardWidget.TYPE_BAR_CHART.equals(type)
                || DashboardWidget.TYPE_LINE_CHART.equals(type);
    }
}
