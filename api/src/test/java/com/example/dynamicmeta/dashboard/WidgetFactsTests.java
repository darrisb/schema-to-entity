package com.example.dynamicmeta.dashboard;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.dynamicmeta.dashboard.WidgetFacts.Fact;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Facts computed from a widget's result rows: one per widget type, with
 * numeric strings read, non-numeric values skipped, percentages rounded to
 * one decimal, division by zero skipped and date-bucket x values relabelled
 * by bucket period.
 */
class WidgetFactsTests {

    private static DashboardWidget widget(String type, String x, List<String> y) {
        return new DashboardWidget("w1", type, "Title", "billing:invoices",
                List.of(), List.of(), Map.of(), List.of(), null, null, x, y, null);
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    private static void assertFact(List<Fact> facts, String name, String label, String value) {
        Fact fact = facts.stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
        assertThat(fact).as("fact " + name).isNotNull();
        assertThat(fact.label()).as("label of " + name).isEqualTo(label);
        assertThat(fact.value()).as("value of " + name).isEqualByComparingTo(value);
    }

    @Test
    void kpiProducesItsSingleValue() {
        List<Fact> facts = WidgetFacts.compute(
                widget("kpi", null, List.of("sum_amount")),
                List.of(row("sum_amount", "152340.75", "count", 41)));
        assertThat(facts).singleElement().isEqualTo(new Fact("value", null,
                new BigDecimal("152340.75")));
    }

    @Test
    void kpiWithoutANumberProducesNoFacts() {
        assertThat(WidgetFacts.compute(
                widget("kpi", null, List.of("sum_amount")), List.of())).isEmpty();
        assertThat(WidgetFacts.compute(
                widget("kpi", null, List.of("sum_amount")),
                List.of(row("sum_amount", "n/a")))).isEmpty();
        assertThat(WidgetFacts.compute(
                widget("kpi", null, List.of()), List.of(row("sum_amount", 12)))).isEmpty();
    }

    @Test
    void tableOnlyCountsRows() {
        List<Fact> facts = WidgetFacts.compute(
                widget("table", null, List.of()),
                List.of(row("id", 1, "amount", "9.99"), row("id", 2, "amount", "3.00"),
                        row("id", 3, "amount", null)));
        assertThat(facts).containsExactly(new Fact("row_count", null, BigDecimal.valueOf(3)));
        assertThat(WidgetFacts.compute(widget("table", null, List.of()), List.of()))
                .containsExactly(new Fact("row_count", null, BigDecimal.ZERO));
    }

    @Test
    void barChartReportsPerFieldTotalsExtremesAndTopShare() {
        DashboardWidget chart = widget("bar-chart", "department_id_name",
                List.of("sum_amount", "count"));
        List<Fact> facts = WidgetFacts.compute(chart, List.of(
                row("department_id_name", "Logistics", "sum_amount", new BigDecimal("60000.00"),
                        "count", 12L),
                row("department_id_name", "Sales", "sum_amount", "84000.50", "count", 30),
                row("department_id_name", "Facilities", "sum_amount", 6000, "count", null)));

        assertFact(facts, "sum_amount_total", null, "150000.50");
        assertFact(facts, "sum_amount_highest", "Sales", "84000.50");
        assertFact(facts, "sum_amount_lowest", "Facilities", "6000");
        assertFact(facts, "sum_amount_points", null, "3");
        assertFact(facts, "sum_amount_top_share_pct", null, "56.0");
        // the null count drops out: only two points for that field
        assertFact(facts, "count_total", null, "42");
        assertFact(facts, "count_highest", "Sales", "30");
        assertFact(facts, "count_lowest", "Logistics", "12");
        assertFact(facts, "count_points", null, "2");
        assertFact(facts, "count_top_share_pct", null, "71.4");

        // a bar chart gets no line-chart trend facts
        assertThat(facts).allMatch(f -> !f.name().contains("change_pct")
                && !f.name().contains("biggest_")
                && !f.name().endsWith("_first") && !f.name().endsWith("_last"));
    }

    @Test
    void barChartSkipsTopShareWhenTotalIsZero() {
        List<Fact> facts = WidgetFacts.compute(
                widget("bar-chart", "department_id_name", List.of("sum_amount")),
                List.of(row("department_id_name", "A", "sum_amount", 0),
                        row("department_id_name", "B", "sum_amount", "0.00")));
        assertFact(facts, "sum_amount_total", null, "0");
        assertFact(facts, "sum_amount_points", null, "2");
        assertThat(facts).noneMatch(f -> f.name().equals("sum_amount_top_share_pct"));
    }

    @Test
    void lineChartReportsTrendFactsWithMonthLabels() {
        List<Fact> facts = WidgetFacts.compute(
                widget("line-chart", "created_at_month", List.of("sum_amount")),
                List.of(row("created_at_month", "2026-01-01", "sum_amount", 100),
                        row("created_at_month", "2026-02-01", "sum_amount", "150"),
                        row("created_at_month", "2026-03-01", "sum_amount", 120.0)));

        assertFact(facts, "sum_amount_total", null, "370");
        assertFact(facts, "sum_amount_highest", "Feb 2026", "150");
        assertFact(facts, "sum_amount_lowest", "Jan 2026", "100");
        assertFact(facts, "sum_amount_points", null, "3");
        assertFact(facts, "sum_amount_first", "Jan 2026", "100");
        assertFact(facts, "sum_amount_last", "Mar 2026", "120");
        assertFact(facts, "sum_amount_change_pct", null, "20.0");
        assertFact(facts, "sum_amount_biggest_increase", "Feb 2026", "50");
        assertFact(facts, "sum_amount_biggest_decrease", "Mar 2026", "-30");

        // a line chart gets no bar-chart share fact
        assertThat(facts).noneMatch(f -> f.name().endsWith("_top_share_pct"));
    }

    @Test
    void lineChartChangePctRoundsAndSkipsZeroFirst() {
        List<Fact> rounded = WidgetFacts.compute(
                widget("line-chart", "created_at_month", List.of("revenue")),
                List.of(row("created_at_month", "2026-01-01", "revenue", 3),
                        row("created_at_month", "2026-02-01", "revenue", 4)));
        // (4 - 3) / 3 * 100 = 33.33... -> one decimal, half up
        assertFact(rounded, "revenue_change_pct", null, "33.3");

        List<Fact> zeroFirst = WidgetFacts.compute(
                widget("line-chart", "created_at_month", List.of("revenue")),
                List.of(row("created_at_month", "2026-01-01", "revenue", 0),
                        row("created_at_month", "2026-02-01", "revenue", 5)));
        assertThat(zeroFirst).noneMatch(f -> f.name().equals("revenue_change_pct"));
        assertFact(zeroFirst, "revenue_biggest_increase", "Feb 2026", "5");
        assertThat(zeroFirst).noneMatch(f -> f.name().equals("revenue_biggest_decrease"));
    }

    @Test
    void quarterAndYearBucketsUseTheirPeriodLabels() {
        List<Fact> quarter = WidgetFacts.compute(
                widget("line-chart", "order_id_order_date_quarter", List.of("sum_amount")),
                List.of(row("order_id_order_date_quarter", "2026-04-01", "sum_amount", 10),
                        row("order_id_order_date_quarter", "2026-01-01", "sum_amount", 40)));
        assertFact(quarter, "sum_amount_highest", "Q1 2026", "40");
        assertFact(quarter, "sum_amount_lowest", "Q2 2026", "10");

        // the same first-day text reads as a plain year under a _year x name
        List<Fact> year = WidgetFacts.compute(
                widget("line-chart", "created_at_year", List.of("count")),
                List.of(row("created_at_year", "2026-01-01", "count", 7)));
        assertFact(year, "count_highest", "2026", "7");
    }

    @Test
    void nonDateAndNonNumericValuesFallBackOrDropOut() {
        List<Fact> facts = WidgetFacts.compute(
                widget("bar-chart", "status", List.of("sum_amount")),
                List.of(row("status", "paid", "sum_amount", "-12.50"),
                        row("status", "draft", "sum_amount", "1,000"),
                        row("status", "open", "sum_amount", null),
                        row("status", "held", "sum_amount", "pending")));
        // grouped labels are not bucket dates, so they stay as written
        assertFact(facts, "sum_amount_highest", "paid", "-12.50");
        assertFact(facts, "sum_amount_points", null, "1");
        assertFact(facts, "sum_amount_total", null, "-12.50");

        // a date under a _month name that is not date text keeps its raw text
        List<Fact> fallback = WidgetFacts.compute(
                widget("bar-chart", "created_at_month", List.of("count")),
                List.of(row("created_at_month", "unknown", "count", 2)));
        assertFact(fallback, "count_highest", "unknown", "2");
    }

    @Test
    void numericStringsAcceptAllBigDecimalForms() {
        List<Fact> facts = WidgetFacts.compute(
                widget("bar-chart", "status", List.of("sum_amount")),
                List.of(row("status", "a", "sum_amount", "1E+3"),
                        row("status", "b", "sum_amount", "+4.5"),
                        row("status", "c", "sum_amount", ".25"),
                        row("status", "d", "sum_amount", "1,000"),
                        row("status", "e", "sum_amount", " 7 ")));
        // scientific notation, leading plus and leading dot read as numbers;
        // thousands separators and surrounding spaces stay non-numeric
        assertFact(facts, "sum_amount_total", null, "1004.75");
        assertFact(facts, "sum_amount_points", null, "3");
        assertFact(facts, "sum_amount_highest", "a", "1000");
        assertFact(facts, "sum_amount_lowest", "c", "0.25");
    }

    @Test
    void chartsWithoutAnyNumberAndOtherTypesProduceNoFacts() {
        assertThat(WidgetFacts.compute(
                widget("line-chart", "created_at_month", List.of("sum_amount")),
                List.of(row("created_at_month", "2026-01-01", "other", 5)))).isEmpty();
        assertThat(WidgetFacts.compute(
                widget("line-chart", "created_at_month", List.of()), List.of())).isEmpty();
        assertThat(WidgetFacts.compute(
                widget("scatter", "x", List.of("y")), List.of(row("x", 1, "y", 2)))).isEmpty();
    }
}
