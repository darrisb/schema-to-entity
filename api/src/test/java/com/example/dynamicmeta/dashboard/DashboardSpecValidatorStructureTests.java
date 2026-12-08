package com.example.dynamicmeta.dashboard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Structure-only validation of dashboard specs: which fields each widget type
 * must and must not have, bounds, and that every problem is reported at once.
 * Each rule is tested from a fully valid widget, changing only the field the
 * rule is about.
 */
class DashboardSpecValidatorStructureTests {

    private static final String ENTITY = "billing:invoices";

    /** A complete, valid kpi widget with the given id and title. */
    private static DashboardWidget kpi(String id, String title) {
        return new DashboardWidget(id, DashboardWidget.TYPE_KPI, title, ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of("sum_amount"), null);
    }

    /** A complete, valid bar-chart widget with the given id and title. */
    private static DashboardWidget barChart(String id, String title) {
        return new DashboardWidget(id, DashboardWidget.TYPE_BAR_CHART, title, ENTITY,
                List.of("status"), List.of("count"), Map.of(), List.of(), null, null,
                "status", List.of("count"), null);
    }

    /** A complete, valid line-chart widget with the given id and title. */
    private static DashboardWidget lineChart(String id, String title) {
        return new DashboardWidget(id, DashboardWidget.TYPE_LINE_CHART, title, ENTITY,
                List.of("created_at:month"), List.of("sum:amount"), Map.of(), List.of(), null, null,
                "created_at_month", List.of("sum_amount"), null);
    }

    /** A complete, valid table widget with the given id and title. */
    private static DashboardWidget table(String id, String title) {
        return new DashboardWidget(id, DashboardWidget.TYPE_TABLE, title, ENTITY,
                List.of(), List.of(), Map.of(), List.of("id", "status", "amount"), null, null,
                null, List.of(), null);
    }

    private static DashboardWidget kpi(DashboardWidget base, Integer limit, String format) {
        return new DashboardWidget(base.id(), base.type(), base.title(), base.entity(),
                base.groupBy(), base.metrics(), base.filters(), base.fields(), base.sort(), limit,
                base.x(), base.y(), format);
    }

    @Test
    void validSpecWithOneWidgetOfEachTypeHasNoErrors() {
        DashboardSpec valid = new DashboardSpec("Revenue overview", List.of(
                kpi("w1", "Paid invoice total"),
                barChart("w2", "Invoices by status"),
                lineChart("w3", "Revenue by month"),
                table("w4", "Recent invoices")));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(valid);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void missingSpecTitleIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec(null, List.of(kpi("w1", "Total"))));

        assertThat(result.errors()).containsExactly("spec: title is required");
    }

    @Test
    void blankSpecTitleIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("   ", List.of(kpi("w1", "Total"))));

        assertThat(result.errors()).containsExactly("spec: title is required");
    }

    @Test
    void tooLongSpecTitleIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("x".repeat(121), List.of(kpi("w1", "Total"))));

        assertThat(result.errors()).containsExactly(
                "spec: title must be at most 120 characters, found 121");
    }

    @Test
    void emptyWidgetListIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of()));

        assertThat(result.errors()).containsExactly("spec must have at least one widget");
    }

    @Test
    void moreThanEightWidgetsIsReported() {
        List<DashboardWidget> nine = java.util.stream.IntStream.rangeClosed(1, 9)
                .mapToObj(i -> kpi("w" + i, "Kpi " + i))
                .toList();

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", nine));

        assertThat(result.errors()).containsExactly("spec must have at most 8 widgets, found 9");
    }

    @Test
    void missingWidgetIdIsReported() {
        DashboardWidget noId = new DashboardWidget(null, DashboardWidget.TYPE_KPI, "Total", ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(noId)));

        assertThat(result.errors()).containsExactly("widget 1: id is required");
    }

    @Test
    void invalidWidgetIdCharactersAreReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(kpi("W1!", "Total"))));

        assertThat(result.errors()).containsExactly(
                "widget 1: id must match [a-z0-9_-]{1,32}, found 'W1!'");
    }

    @Test
    void tooLongWidgetIdIsReported() {
        String longId = "a".repeat(33);
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(kpi(longId, "Total"))));

        assertThat(result.errors()).containsExactly(
                "widget 1: id must match [a-z0-9_-]{1,32}, found '" + longId + "'");
    }

    @Test
    void duplicateWidgetIdsAreReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(
                        kpi("w1", "Total"), kpi("w1", "Other"))));

        assertThat(result.errors()).containsExactly("w1: id 'w1' is used more than once");
    }

    @Test
    void unknownWidgetTypeIsReported() {
        DashboardWidget badType = new DashboardWidget("w1", "pie-chart", "By status", ENTITY,
                List.of("status"), List.of("count"), Map.of(), List.of(), null, null,
                "status", List.of("count"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(badType)));

        assertThat(result.errors()).containsExactly(
                "w1: type must be one of kpi, bar-chart, line-chart, table, found 'pie-chart'");
    }

    @Test
    void missingWidgetTitleIsReported() {
        DashboardWidget noTitle = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, null, ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(noTitle)));

        assertThat(result.errors()).containsExactly("w1: title is required");
    }

    @Test
    void tooLongWidgetTitleIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(kpi("w1", "x".repeat(121)))));

        assertThat(result.errors()).containsExactly(
                "w1: title must be at most 120 characters, found 121");
    }

    @Test
    void tooLongWidgetDescriptionIsReported() {
        DashboardWidget widget = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                "x".repeat(301), ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(widget)));

        assertThat(result.errors()).containsExactly(
                "w1: description must be at most 300 characters, found 301");
    }

    @Test
    void nullBlankOrShortWidgetDescriptionIsAccepted() {
        // Description is optional: absent, blank and exactly-300 are all fine.
        for (String description : List.of("", "   ", "x".repeat(300))) {
            DashboardWidget widget = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                    description, ENTITY,
                    List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                    List.of("sum_amount"), null);

            assertThat(DashboardSpecValidator.validateStructure(
                    new DashboardSpec("Revenue overview", List.of(widget))).isValid()).isTrue();
        }
        assertThat(DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(kpi("w1", "Total"))))
                .isValid()).isTrue();
    }

    @Test
    void unknownFormatIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview",
                        List.of(kpi(kpi("w1", "Total"), null, "kilograms"))));

        assertThat(result.errors()).containsExactly(
                "w1: format must be one of number, currency, percent, found 'kilograms'");
    }

    @Test
    void kpiWithoutMetricIsReported() {
        DashboardWidget noMetric = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                ENTITY, List.of(), List.of(), Map.of(), List.of(), null, null, null,
                List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(noMetric)));

        assertThat(result.errors()).containsExactly("w1: kpi needs at least one metric");
    }

    @Test
    void kpiWithFieldsIsReported() {
        DashboardWidget withFields = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                ENTITY, List.of(), List.of("sum:amount"), Map.of(), List.of("id", "status"),
                null, null, null, List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(withFields)));

        assertThat(result.errors()).containsExactly("w1: kpi must not have fields");
    }

    @Test
    void kpiWithWrongNumberOfYNamesIsReported() {
        DashboardWidget two = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total", ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of("sum_amount", "count"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(two)));

        assertThat(result.errors()).containsExactly(
                "w1: kpi must have exactly one y name, found 2");

        DashboardWidget none = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total", ENTITY,
                List.of(), List.of("sum:amount"), Map.of(), List.of(), null, null, null,
                List.of(), null);
        result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(none)));

        assertThat(result.errors()).containsExactly(
                "w1: kpi must have exactly one y name, found 0");
    }

    @Test
    void barChartWithoutGroupByMetricOrXIsReported() {
        DashboardWidget bare = new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By status",
                ENTITY, List.of(), List.of(), Map.of(), List.of(), null, null, null,
                List.of("count"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(bare)));

        assertThat(result.errors()).containsExactlyInAnyOrder(
                "w1: bar-chart needs at least one groupBy",
                "w1: bar-chart needs at least one metric",
                "w1: bar-chart needs an x name");
    }

    @Test
    void barChartWithMoreThanOneYNameIsReported() {
        DashboardWidget two = new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By status",
                ENTITY, List.of("status"), List.of("count"), Map.of(), List.of(), null, null,
                "status", List.of("count", "sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(two)));

        assertThat(result.errors()).containsExactly(
                "w1: bar-chart must have exactly one y name, found 2");
    }

    @Test
    void lineChartWithTooManyYNamesIsReported() {
        DashboardWidget six = new DashboardWidget("w1", DashboardWidget.TYPE_LINE_CHART, "By month",
                ENTITY, List.of("created_at:month"), List.of("sum:amount"), Map.of(), List.of(),
                null, null, "created_at_month", List.of("a", "b", "c", "d", "e", "f"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(six)));

        assertThat(result.errors()).containsExactly(
                "w1: line-chart must have between 1 and 5 y names, found 6");
    }

    @Test
    void tableWithMetricsIsReported() {
        DashboardWidget withMetrics = new DashboardWidget("w1", DashboardWidget.TYPE_TABLE,
                "Invoices", ENTITY, List.of(), List.of("count"), Map.of(),
                List.of("id", "status"), null, null, null, List.of(), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(withMetrics)));

        assertThat(result.errors()).containsExactly("w1: table must not have metrics");
    }

    @Test
    void tableWithGroupByIsReported() {
        DashboardWidget withGroupBy = new DashboardWidget("w1", DashboardWidget.TYPE_TABLE,
                "Invoices", ENTITY, List.of("status"), List.of(), Map.of(),
                List.of("id", "status"), null, null, null, List.of(), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(withGroupBy)));

        assertThat(result.errors()).containsExactly("w1: table must not have groupBy");
    }

    @Test
    void tableWithNoFieldsIsReported() {
        DashboardWidget noFields = new DashboardWidget("w1", DashboardWidget.TYPE_TABLE,
                "Invoices", ENTITY, List.of(), List.of(), Map.of(), List.of(), null, null, null,
                List.of(), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(noFields)));

        assertThat(result.errors()).containsExactly(
                "w1: table must have between 1 and 12 fields, found 0");
    }

    @Test
    void tableWithTooManyFieldsIsReported() {
        DashboardWidget thirteen = new DashboardWidget("w1", DashboardWidget.TYPE_TABLE, "Invoices",
                ENTITY, List.of(), List.of(), Map.of(),
                List.of("f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "f10", "f11", "f12",
                        "f13"),
                null, null, null, List.of(), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(thirteen)));

        assertThat(result.errors()).containsExactly(
                "w1: table must have between 1 and 12 fields, found 13");
    }

    @Test
    void outOfRangeLimitIsReported() {
        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(
                        kpi(kpi("w1", "Total"), 0, null), kpi(kpi("w2", "Other"), 101, null))));

        assertThat(result.errors()).containsExactlyInAnyOrder(
                "w1: limit must be between 1 and 100, found 0",
                "w2: limit must be between 1 and 100, found 101");
    }

    @Test
    void moreThanTenFiltersIsReported() {
        Map<String, String> filters = new LinkedHashMap<>();
        for (int i = 1; i <= 11; i++) {
            filters.put("eq.col" + i, "v" + i);
        }
        DashboardWidget crowded = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                ENTITY, List.of(), List.of("sum:amount"), filters, List.of(), null, null, null,
                List.of("sum_amount"), null);

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(crowded)));

        assertThat(result.errors()).containsExactly(
                "w1: at most 10 filters are allowed, found 11");
    }

    @Test
    void severalProblemsAreAllReportedTogether() {
        DashboardWidget badKpi = new DashboardWidget("KPI 1", "donut", null, ENTITY,
                List.of(), List.of(), Map.of(), List.of("id"), null, 0, null, List.of(), "heavy");
        DashboardWidget badTable = new DashboardWidget("w2", DashboardWidget.TYPE_TABLE, "Invoices",
                ENTITY, List.of("status"), List.of("count"), Map.of(), List.of(), null, null,
                null, List.of(), null);
        DashboardSpec bad = new DashboardSpec(null, List.of(badKpi, badTable, badTable));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(bad);

        assertThat(result.isValid()).isFalse();
        assertThat(result.errors()).containsExactlyInAnyOrder(
                "spec: title is required",
                "widget 1: id must match [a-z0-9_-]{1,32}, found 'KPI 1'",
                "widget 1: type must be one of kpi, bar-chart, line-chart, table, found 'donut'",
                "widget 1: title is required",
                "widget 1: format must be one of number, currency, percent, found 'heavy'",
                "widget 1: limit must be between 1 and 100, found 0",
                "w2: id 'w2' is used more than once",
                "w2: table must not have metrics",
                "w2: table must not have groupBy",
                "w2: table must have between 1 and 12 fields, found 0",
                // the duplicate w2 occurrence is reported too
                "w2: table must not have metrics",
                "w2: table must not have groupBy",
                "w2: table must have between 1 and 12 fields, found 0");
    }

    @Test
    void filterKeysMustCarryAnOperatorPrefix() {
        DashboardWidget base = kpi("w1", "Total");
        DashboardWidget widget = new DashboardWidget(base.id(), base.type(), base.title(),
                base.entity(), base.groupBy(), base.metrics(),
                Map.of("eq.status", "paid", "limit", "5000"), base.fields(), base.sort(),
                base.limit(), base.x(), base.y(), base.format());

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Overview", List.of(widget)));

        assertThat(result.errors()).singleElement().asString()
                .startsWith("w1: filter 'limit' must be operator.column");
    }

    /** Same widget with the given filters. */
    private static DashboardWidget filtered(DashboardWidget base, Map<String, String> filters) {
        return new DashboardWidget(base.id(), base.type(), base.title(),
                base.entity(), base.groupBy(), base.metrics(), filters, base.fields(),
                base.sort(), base.limit(), base.x(), base.y(), base.format());
    }

    @Test
    void relatedFilterKeysPassStructureForAggregateWidgets() {
        // operator.fk_column->target_column is a valid filter key shape on
        // kpis and charts; the query stage checks the link and the value.
        for (DashboardWidget base : List.of(kpi("w1", "Total"), barChart("w2", "By status"),
                lineChart("w3", "By month"))) {
            DashboardWidget widget = filtered(base, Map.of(
                    "neq.order_id->status", "cancelled",
                    "gte.order_id->order_date", "2025-01-01"));

            assertThat(DashboardSpecValidator.validateStructure(
                    new DashboardSpec("Overview", List.of(widget))).isValid()).isTrue();
        }
    }

    @Test
    void relatedFilterOnATableWidgetIsReported() {
        DashboardWidget widget = filtered(table("w1", "Invoices"),
                Map.of("neq.order_id->status", "cancelled"));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Overview", List.of(widget)));

        assertThat(result.errors()).containsExactly(
                "w1: related filters work on charts and KPIs, not tables");
    }

    @Test
    void relatedFilterKeyWithTwoArrowsIsReported() {
        DashboardWidget widget = filtered(kpi("w1", "Total"),
                Map.of("eq.order_id->status->extra", "cancelled"));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec("Overview", List.of(widget)));

        assertThat(result.errors()).singleElement().asString()
                .startsWith("w1: filter 'eq.order_id->status->extra'"
                        + " must be operator.column or operator.fk_column->target_column");
    }

    /** A complete, valid interpretation naming the entity of the widgets below. */
    private static DashboardInterpretation interpretation() {
        return new DashboardInterpretation(
                "Paid revenue per month since January 2026",
                "sum of amount",
                ENTITY,
                List.of("status is paid", "created on or after 2026-01-01"),
                "by month",
                List.of("revenue means paid invoices"));
    }

    @Test
    void specWithInterpretationIsValid() {
        DashboardSpec spec = new DashboardSpec(interpretation(), "Revenue overview",
                List.of(kpi("w1", "Total")));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(spec);

        assertThat(result.isValid()).isTrue();
    }

    @Test
    void interpretationIsReadFromJsonAndNullListsBecomeEmpty() throws Exception {
        String json = """
                {"interpretation": {"restated": "Paid revenue per month",
                   "measure": "sum of amount", "from": "billing:invoices",
                   "breakdown": "by month"},
                 "title": "Revenue overview", "widgets": []}""";

        DashboardSpec spec = new ObjectMapper().readValue(json, DashboardSpec.class);

        assertThat(spec.interpretation().restated()).isEqualTo("Paid revenue per month");
        assertThat(spec.interpretation().measure()).isEqualTo("sum of amount");
        assertThat(spec.interpretation().from()).isEqualTo("billing:invoices");
        assertThat(spec.interpretation().breakdown()).isEqualTo("by month");
        assertThat(spec.interpretation().filters()).isEmpty();
        assertThat(spec.interpretation().assumptions()).isEmpty();
    }

    @Test
    void specWithoutInterpretationStillValidates() throws Exception {
        // A spec written before the interpretation, or one that simply omits
        // it, reads with a null interpretation and validates unchanged.
        String json = """
                {"title": "Revenue overview", "widgets": [
                  {"id": "w1", "type": "kpi", "title": "Total",
                   "entity": "billing:invoices", "metrics": ["sum:amount"],
                   "y": ["sum_amount"]}]}""";

        DashboardSpec spec = new ObjectMapper().readValue(json, DashboardSpec.class);

        assertThat(spec.interpretation()).isNull();
        assertThat(DashboardSpecValidator.validateStructure(spec).isValid()).isTrue();
        assertThat(DashboardSpecValidator.validateStructure(
                new DashboardSpec("Revenue overview", List.of(kpi("w1", "Total"))))
                .isValid()).isTrue();
    }

    @Test
    void interpretationWithoutRestatedIsReported() {
        for (String restated : List.of("", "   ")) {
            DashboardInterpretation bare = new DashboardInterpretation(restated,
                    "sum of amount", ENTITY, List.of(), null, List.of());

            assertThat(DashboardSpecValidator.validateStructure(
                    new DashboardSpec(bare, "Overview", List.of(kpi("w1", "Total"))))
                    .errors()).containsExactly("interpretation: restated is required");
        }
        DashboardInterpretation none = new DashboardInterpretation(null, null, null,
                null, null, null);

        assertThat(DashboardSpecValidator.validateStructure(
                new DashboardSpec(none, "Overview", List.of(kpi("w1", "Total"))))
                .errors()).containsExactly("interpretation: restated is required");
    }

    @Test
    void overLongInterpretationTextsAreReported() {
        DashboardInterpretation crowded = new DashboardInterpretation(
                "r".repeat(201), "m".repeat(201), "f".repeat(201), List.of("a".repeat(201)),
                "b".repeat(201), List.of("s".repeat(201)));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec(crowded, "Overview", List.of(kpi("w1", "Total"))));

        assertThat(result.errors()).containsExactlyInAnyOrder(
                "interpretation: restated must be at most 200 characters, found 201",
                "interpretation: measure must be at most 200 characters, found 201",
                "interpretation: from must be at most 200 characters, found 201",
                "interpretation: filter must be at most 200 characters, found 201",
                "interpretation: breakdown must be at most 200 characters, found 201",
                "interpretation: assumption must be at most 200 characters, found 201");
    }

    @Test
    void exactlyTwoHundredCharacterInterpretationTextsAreAccepted() {
        DashboardInterpretation full = new DashboardInterpretation("r".repeat(200),
                "m".repeat(200), ENTITY, List.of("a".repeat(200)), "b".repeat(200),
                List.of("s".repeat(200)));

        assertThat(DashboardSpecValidator.validateStructure(
                new DashboardSpec(full, "Overview", List.of(kpi("w1", "Total"))))
                .isValid()).isTrue();
    }

    @Test
    void tooManyInterpretationFiltersOrAssumptionsAreReported() {
        DashboardInterpretation crowded = new DashboardInterpretation("Paid revenue by month",
                null, null,
                List.of("f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9"),
                null, List.of("a1", "a2", "a3", "a4", "a5", "a6"));

        DashboardValidationResult result = DashboardSpecValidator.validateStructure(
                new DashboardSpec(crowded, "Overview", List.of(kpi("w1", "Total"))));

        assertThat(result.errors()).containsExactlyInAnyOrder(
                "interpretation: at most 8 filters are allowed, found 9",
                "interpretation: at most 5 assumptions are allowed, found 6");
    }
}
