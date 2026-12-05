package com.example.dynamicmeta.dashboard;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SM-002: turns the rows one widget's query returned into a small flat list of
 * facts a data summary may mention. Pure computation over the widget's spec and
 * its result rows: no LLM, no JDBC, no mutation of anything.
 * <p>
 * Numbers are read as {@link BigDecimal} from numbers or plain numeric strings
 * (the way {@code /api/data} rows arrive, including whole numbers beyond 2^53
 * that were turned into strings); a row whose value for a field is missing or
 * not numeric is skipped for that field. What is computed per widget type:
 * <ul>
 *   <li>kpi — {@code value} from the single y field of the first row;</li>
 *   <li>bar-chart and line-chart, per y field — {@code <field>_total},
 *       {@code <field>_highest} and {@code <field>_lowest} labelled with the x
 *       value, and {@code <field>_points}; bar charts add
 *       {@code <field>_top_share_pct} (highest / total, skipped when the total
 *       is zero), line charts {@code <field>_first}, {@code <field>_last},
 *       {@code <field>_change_pct} (skipped when the first value is zero),
 *       {@code <field>_biggest_increase} and {@code <field>_biggest_decrease}
 *       (signed change between consecutive points, labelled with the later
 *       point, omitted when there is no such change);</li>
 *   <li>table — only {@code row_count};</li>
 *   <li>anything else — no facts.</li>
 * </ul>
 * Percentages are rounded to one decimal, half up. A chart whose y fields have
 * no numeric values at all produces no facts, so a summary simply has nothing
 * to mention for it.
 * <p>
 * Point labels are the x column's text, except when x names a date bucket
 * (it ends in {@code _month}, {@code _quarter} or {@code _year}): a bucket
 * value is the ISO first day of its period (see {@code DateBucketValue}), so
 * it is relabelled as {@code Mar 2026}, {@code Q1 2026} or {@code 2026}.
 */
public final class WidgetFacts {

    /** One named number a summary may mention, with an optional point label. */
    public record Fact(String name, String label, BigDecimal value) {
    }

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final DateTimeFormatter MONTH_LABEL =
            DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);

    private WidgetFacts() {
    }

    /** Computes the facts for one widget from the rows its query returned. */
    public static List<Fact> compute(DashboardWidget widget, List<Map<String, Object>> rows) {
        List<Map<String, Object>> safeRows = rows == null ? List.of() : rows;
        String type = widget.type() == null ? "" : widget.type();
        if (DashboardWidget.TYPE_TABLE.equals(type)) {
            return List.of(new Fact("row_count", null, BigDecimal.valueOf(safeRows.size())));
        }
        if (DashboardWidget.TYPE_KPI.equals(type)) {
            return kpiFacts(widget, safeRows);
        }
        boolean bar = DashboardWidget.TYPE_BAR_CHART.equals(type);
        boolean line = DashboardWidget.TYPE_LINE_CHART.equals(type);
        if (!bar && !line) {
            return List.of();
        }
        List<Fact> facts = new ArrayList<>();
        for (String field : widget.y()) {
            addChartFacts(widget.x(), field, safeRows, bar, line, facts);
        }
        return List.copyOf(facts);
    }

    private static List<Fact> kpiFacts(DashboardWidget widget, List<Map<String, Object>> rows) {
        if (widget.y().isEmpty() || rows.isEmpty()) {
            return List.of();
        }
        BigDecimal value = decimal(rows.get(0).get(widget.y().get(0)));
        return value == null ? List.of() : List.of(new Fact("value", null, value));
    }

    private static void addChartFacts(String x,
                                      String field,
                                      List<Map<String, Object>> rows,
                                      boolean bar,
                                      boolean line,
                                      List<Fact> facts) {
        List<Point> points = points(x, field, rows);
        if (points.isEmpty()) {
            return;
        }
        BigDecimal total = BigDecimal.ZERO;
        Point highest = points.get(0);
        Point lowest = points.get(0);
        for (Point point : points) {
            total = total.add(point.value());
            if (point.value().compareTo(highest.value()) > 0) {
                highest = point;
            }
            if (point.value().compareTo(lowest.value()) < 0) {
                lowest = point;
            }
        }
        facts.add(new Fact(field + "_total", null, total));
        facts.add(new Fact(field + "_highest", highest.label(), highest.value()));
        facts.add(new Fact(field + "_lowest", lowest.label(), lowest.value()));
        facts.add(new Fact(field + "_points", null, BigDecimal.valueOf(points.size())));
        if (bar && total.signum() != 0) {
            facts.add(new Fact(field + "_top_share_pct", null,
                    highest.value().multiply(HUNDRED).divide(total, 1, RoundingMode.HALF_UP)));
        }
        if (line) {
            addTrendFacts(field, points, facts);
        }
    }

    /** First, last and change facts for a line chart's points, in query order. */
    private static void addTrendFacts(String field, List<Point> points, List<Fact> facts) {
        Point first = points.get(0);
        Point last = points.get(points.size() - 1);
        facts.add(new Fact(field + "_first", first.label(), first.value()));
        facts.add(new Fact(field + "_last", last.label(), last.value()));
        if (first.value().signum() != 0) {
            facts.add(new Fact(field + "_change_pct", null,
                    last.value().subtract(first.value()).multiply(HUNDRED)
                            .divide(first.value(), 1, RoundingMode.HALF_UP)));
        }
        BigDecimal biggestIncrease = null;
        BigDecimal biggestDecrease = null;
        String increaseLabel = null;
        String decreaseLabel = null;
        for (int i = 1; i < points.size(); i++) {
            BigDecimal change = points.get(i).value().subtract(points.get(i - 1).value());
            if (change.signum() > 0
                    && (biggestIncrease == null || change.compareTo(biggestIncrease) > 0)) {
                biggestIncrease = change;
                increaseLabel = points.get(i).label();
            }
            if (change.signum() < 0
                    && (biggestDecrease == null || change.compareTo(biggestDecrease) < 0)) {
                biggestDecrease = change;
                decreaseLabel = points.get(i).label();
            }
        }
        if (biggestIncrease != null) {
            facts.add(new Fact(field + "_biggest_increase", increaseLabel, biggestIncrease));
        }
        if (biggestDecrease != null) {
            facts.add(new Fact(field + "_biggest_decrease", decreaseLabel, biggestDecrease));
        }
    }

    /** A labelled numeric point: rows whose value is missing or non-numeric drop out. */
    private record Point(String label, BigDecimal value) {
    }

    private static List<Point> points(String x, String field, List<Map<String, Object>> rows) {
        List<Point> points = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            BigDecimal value = decimal(row.get(field));
            if (value != null) {
                Object xValue = x == null ? null : row.get(x);
                points.add(new Point(label(x, xValue), value));
            }
        }
        return points;
    }

    /**
     * A point's display label: date-bucket columns are relabelled by bucket
     * period ({@code Mar 2026}, {@code Q1 2026}, {@code 2026}), anything else
     * keeps its own text; values that are not date text fall back to text too.
     */
    private static String label(String x, Object value) {
        if (value == null || x == null) {
            return null;
        }
        LocalDate day = switch (bucketSuffix(x)) {
            case "_month", "_quarter", "_year" -> toLocalDate(value);
            default -> null;
        };
        if (day == null) {
            return String.valueOf(value);
        }
        if (x.endsWith("_month")) {
            return day.format(MONTH_LABEL);
        }
        if (x.endsWith("_quarter")) {
            return "Q" + ((day.getMonthValue() - 1) / 3 + 1) + " " + day.getYear();
        }
        return String.valueOf(day.getYear());
    }

    /** The bucket part of an output name like {@code created_at_month}, or empty. */
    private static String bucketSuffix(String x) {
        for (String suffix : List.of("_month", "_quarter", "_year")) {
            if (x.endsWith(suffix)) {
                return suffix;
            }
        }
        return "";
    }

    /** Reads the date part of bucket text or of a date object, as {@code DateBucketValue} does. */
    private static LocalDate toLocalDate(Object value) {
        if (value instanceof LocalDate day) {
            return day;
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime.toLocalDate();
        }
        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.toLocalDate();
        }
        if (!(value instanceof String text)) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException notADate) {
            // timestamps may read as local or offset date-time text instead
        }
        try {
            return LocalDateTime.parse(text).toLocalDate();
        } catch (DateTimeParseException notLocal) {
            // fall through
        }
        try {
            return OffsetDateTime.parse(text).toLocalDate();
        } catch (DateTimeParseException notOffset) {
            return null;
        }
    }

    /**
     * Reads a row value as a number: numeric types and strings {@code BigDecimal}
     * itself accepts (plain decimals, a leading sign, scientific notation), else
     * null; strings with anything numeric does not allow (commas, spaces, words)
     * stay non-numeric.
     */
    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof BigInteger bigInteger) {
            return new BigDecimal(bigInteger);
        }
        if (value instanceof Number number) {
            try {
                return new BigDecimal(number.toString());
            } catch (NumberFormatException notFinite) {
                return null;
            }
        }
        if (value instanceof String text) {
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException notNumeric) {
                return null;
            }
        }
        return null;
    }
}
