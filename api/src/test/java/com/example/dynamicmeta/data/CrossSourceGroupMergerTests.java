package com.example.dynamicmeta.data;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RG-004 step 3: the pure merge of a cross-source aggregate. Rows come from
 * step 1 keyed by the link column, target values from step 2, and the merger
 * replaces, merges, sorts and limits them — no JDBC anywhere.
 */
class CrossSourceGroupMergerTests {

    private static final ColumnModel ID =
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false);

    private static final CrossSourceGroupMerger.GroupOutput REGION =
            new CrossSourceGroupMerger.GroupOutput("CUSTOMER_ID_region", false);

    private static final List<CrossSourceGroupMerger.MetricOutput> COUNT_SUM_MIN_MAX = List.of(
            new CrossSourceGroupMerger.MetricOutput("count", AggregateSpec.Function.COUNT),
            new CrossSourceGroupMerger.MetricOutput("sum_amount", AggregateSpec.Function.SUM),
            new CrossSourceGroupMerger.MetricOutput("min_amount", AggregateSpec.Function.MIN),
            new CrossSourceGroupMerger.MetricOutput("max_amount", AggregateSpec.Function.MAX));

    @Test
    void linkValuesMappingToTheSameTargetMergeTheirMetrics() {
        List<Map<String, Object>> rows = List.of(
                row(1L, 2L, "30.00", "10.00", "20.00"),
                row(2L, 1L, "30.00", "30.00", "30.00"),
                row(3L, 1L, "5.00", "5.00", "5.00"));
        var replacement = replacement(Map.of(
                DataQueryService.matchKey(1L, ID), "east",
                DataQueryService.matchKey(2L, ID), "east",
                DataQueryService.matchKey(3L, ID), "west"));

        List<Map<String, Object>> merged = CrossSourceGroupMerger.merge(rows,
                List.of(REGION), List.of(replacement), COUNT_SUM_MIN_MAX, null, null);

        // Default order follows the SQL default: count descending.
        assertThat(merged).extracting(row -> row.get("CUSTOMER_ID_region"))
                .containsExactly("east", "west");
        assertThat(merged.getFirst()).doesNotContainKey("CUSTOMER_ID");
        assertThat(merged.getFirst()).containsEntry("count", 3L)
                .containsEntry("sum_amount", new BigDecimal("60.00"))
                .containsEntry("min_amount", new BigDecimal("10.00"))
                .containsEntry("max_amount", new BigDecimal("30.00"));
        assertThat(merged.get(1)).containsEntry("count", 1L)
                .containsEntry("sum_amount", new BigDecimal("5.00"));
    }

    @Test
    void unmatchedAndNullLinksLandInOneNullGroup() {
        List<Map<String, Object>> rows = List.of(
                row(1L, 2L, "30.00", "10.00", "20.00"),
                row(9L, 1L, "7.00", "7.00", "7.00"),
                row(null, 1L, "4.00", "4.00", "4.00"));
        var replacement = replacement(Map.of(DataQueryService.matchKey(1L, ID), "east"));

        List<Map<String, Object>> merged = CrossSourceGroupMerger.merge(rows,
                List.of(REGION), List.of(replacement), COUNT_SUM_MIN_MAX,
                new AggregateSpec.Sort("CUSTOMER_ID_region", QuerySpec.Direction.ASC), null);

        // Ascending puts the null group last, like the SQL default.
        assertThat(merged).extracting(row -> row.get("CUSTOMER_ID_region"))
                .containsExactly("east", null);
        assertThat(merged.get(1)).containsEntry("count", 2L)
                .containsEntry("sum_amount", new BigDecimal("11.00"))
                .containsEntry("min_amount", new BigDecimal("4.00"))
                .containsEntry("max_amount", new BigDecimal("7.00"));
    }

    @Test
    void nullMetricPartsFallAwayWhenCombining() {
        var replacement = replacement(Map.of(
                DataQueryService.matchKey(1L, ID), "east",
                DataQueryService.matchKey(2L, ID), "east"));
        List<CrossSourceGroupMerger.MetricOutput> metrics = List.of(
                new CrossSourceGroupMerger.MetricOutput("count", AggregateSpec.Function.COUNT),
                new CrossSourceGroupMerger.MetricOutput("min_amount", AggregateSpec.Function.MIN),
                new CrossSourceGroupMerger.MetricOutput("max_amount", AggregateSpec.Function.MAX));

        List<Map<String, Object>> merged = CrossSourceGroupMerger.merge(
                List.of(rowWithNulls(1L, 1L), rowWithNulls(2L, 2L)),
                List.of(REGION), List.of(replacement), metrics, null, null);

        assertThat(merged).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("count", 3L);
            // null + x = x: the min and max of a null pair stay null.
            assertThat(row.get("min_amount")).isNull();
            assertThat(row.get("max_amount")).isNull();
        });
    }

    @Test
    void avgCannotBeCombined() {
        var replacement = replacement(Map.of(
                DataQueryService.matchKey(1L, ID), "east",
                DataQueryService.matchKey(2L, ID), "east"));

        assertThatThrownBy(() -> CrossSourceGroupMerger.merge(
                List.of(row(1L, 1L, "5.00", "5.00", "5.00"), row(2L, 1L, "7.00", "7.00", "7.00")),
                List.of(REGION), List.of(replacement),
                List.of(new CrossSourceGroupMerger.MetricOutput(
                        "avg_amount", AggregateSpec.Function.AVG)), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("avg cannot be combined across databases; use sum and count");
    }

    @Test
    void sortAndLimitApplyToTheMergedRows() {
        List<Map<String, Object>> rows = List.of(
                row(1L, 5L, "10.00", "2.00", "4.00"),
                row(2L, 2L, "20.00", "6.00", "8.00"),
                row(3L, 9L, "30.00", "1.00", "3.00"));
        var replacement = replacement(Map.of(
                DataQueryService.matchKey(1L, ID), "alpha",
                DataQueryService.matchKey(2L, ID), "beta",
                DataQueryService.matchKey(3L, ID), "gamma"));
        List<CrossSourceGroupMerger.MetricOutput> metrics = List.of(
                new CrossSourceGroupMerger.MetricOutput("count", AggregateSpec.Function.COUNT),
                new CrossSourceGroupMerger.MetricOutput("sum_amount", AggregateSpec.Function.SUM));

        List<Map<String, Object>> descending = CrossSourceGroupMerger.merge(rows,
                List.of(REGION), List.of(replacement), metrics,
                new AggregateSpec.Sort("CUSTOMER_ID_region", QuerySpec.Direction.DESC), null);
        assertThat(descending).extracting(row -> row.get("CUSTOMER_ID_region"))
                .containsExactly("gamma", "beta", "alpha");

        // Sorting by a metric output name and limiting it.
        List<Map<String, Object>> topTwo = CrossSourceGroupMerger.merge(rows,
                List.of(REGION), List.of(replacement), metrics,
                new AggregateSpec.Sort("Sum_Amount", QuerySpec.Direction.DESC), 2);
        assertThat(topTwo).extracting(row -> row.get("CUSTOMER_ID_region"))
                .containsExactly("gamma", "beta");
    }

    @Test
    void unknownSortNameIsRefused() {
        var replacement = replacement(Map.of());

        assertThatThrownBy(() -> CrossSourceGroupMerger.merge(
                List.of(row(1L, 1L, "5.00", "5.00", "5.00")),
                List.of(REGION), List.of(replacement), COUNT_SUM_MIN_MAX,
                new AggregateSpec.Sort("nope", null), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown aggregate sort column 'nope'");
    }

    @Test
    void bucketedPlainGroupsKeepTheirChronologicalDefault() {
        CrossSourceGroupMerger.GroupOutput month =
                new CrossSourceGroupMerger.GroupOutput("created_at_month", true);
        var replacement = replacement(Map.of(DataQueryService.matchKey(1L, ID), "east"));

        List<Map<String, Object>> merged = CrossSourceGroupMerger.merge(
                List.of(bucketRow("2026-02-01", 1L, 1L), bucketRow("2026-01-01", 2L, 5L)),
                List.of(month, REGION), List.of(replacement),
                List.of(new CrossSourceGroupMerger.MetricOutput(
                        "count", AggregateSpec.Function.COUNT)), null, null);

        // The bucket wins the default order over count-descending, like SQL.
        assertThat(merged).extracting(row -> row.get("created_at_month"))
                .containsExactly("2026-01-01", "2026-02-01");
    }

    @Test
    void linkValuesMatchTargetKeysAcrossNumericTypes() {
        // The base renders its key as BigDecimal, the target lookup keyed it
        // from a Long: they must still match by value through matchKey.
        Map<Object, Object> targets = new LinkedHashMap<>();
        targets.put(DataQueryService.matchKey(5L, ID), "east");

        List<Map<String, Object>> merged = CrossSourceGroupMerger.merge(
                List.of(row(new BigDecimal("5.00"), 2L, "10.00", "4.00", "6.00")),
                List.of(REGION), List.of(replacement(targets)), COUNT_SUM_MIN_MAX, null, null);

        assertThat(merged).singleElement()
                .extracting(row -> row.get("CUSTOMER_ID_region")).isEqualTo("east");
    }

    private static CrossSourceGroupMerger.Replacement replacement(Map<Object, Object> targets) {
        return new CrossSourceGroupMerger.Replacement(
                "CUSTOMER_ID", "CUSTOMER_ID_region", ID, targets);
    }

    /** One step-1 row: the link value plus count, sum, min and max of amount. */
    private static Map<String, Object> row(Object link, Long count, String sum, String min,
                                           String max) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("CUSTOMER_ID", link);
        row.put("count", count);
        row.put("sum_amount", new BigDecimal(sum));
        row.put("min_amount", new BigDecimal(min));
        row.put("max_amount", new BigDecimal(max));
        return row;
    }

    /** A row with a link value, a count and null min and max, as SQL gives for an all-null column. */
    private static Map<String, Object> rowWithNulls(long link, long count) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("CUSTOMER_ID", link);
        row.put("count", count);
        row.put("min_amount", null);
        row.put("max_amount", null);
        return row;
    }

    private static Map<String, Object> bucketRow(String month, Object link, long count) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("created_at_month", month);
        row.put("CUSTOMER_ID", link);
        row.put("count", count);
        return row;
    }
}
