package com.example.dynamicmeta.dashboard;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DashboardSpecRepairTests {

    @Test
    void outputNameMetricsBecomeInputForm() {
        assertThat(DashboardSpecRepair.metricInputForm("sum_line_total")).isEqualTo("sum:line_total");
        assertThat(DashboardSpecRepair.metricInputForm("AVG_amount")).isEqualTo("avg:amount");
        assertThat(DashboardSpecRepair.metricInputForm("count_id")).isEqualTo("count:id");
    }

    @Test
    void wellFormedAndUnknownMetricsAreKept() {
        assertThat(DashboardSpecRepair.metricInputForm("sum:line_total")).isEqualTo("sum:line_total");
        assertThat(DashboardSpecRepair.metricInputForm("count")).isEqualTo("count");
        assertThat(DashboardSpecRepair.metricInputForm("total_sales")).isEqualTo("total_sales");
        assertThat(DashboardSpecRepair.metricInputForm("median_amount")).isEqualTo("median_amount");
    }

    @Test
    void chartAndKpiFieldsAreDroppedButTableFieldsAreKept() {
        DashboardSpec spec = new DashboardSpec("T", List.of(
                widget("w1", DashboardWidget.TYPE_LINE_CHART, List.of("sum:total"), List.of("id")),
                widget("w2", DashboardWidget.TYPE_KPI, List.of("count"), List.of("id")),
                widget("w3", DashboardWidget.TYPE_TABLE, List.of(), List.of("id", "status"))));

        DashboardSpec repaired = DashboardSpecRepair.repair(spec);

        assertThat(repaired.widgets().get(0).fields()).isEmpty();
        assertThat(repaired.widgets().get(1).fields()).isEmpty();
        assertThat(repaired.widgets().get(2).fields()).containsExactly("id", "status");
        assertThat(repaired.widgets().get(0).metrics()).containsExactly("sum:total");
    }

    @Test
    void kpiWithoutGroupsLosesItsX() {
        DashboardWidget kpi = new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total",
                "entity:table", List.of(), List.of("sum:total"), Map.of(), List.of(), null,
                null, "sum_total", List.of("sum_total"), null);

        DashboardWidget repaired = DashboardSpecRepair.repair(
                new DashboardSpec("T", List.of(kpi))).widgets().get(0);

        assertThat(repaired.x()).isNull();
        assertThat(repaired.y()).containsExactly("sum_total");
    }

    @Test
    void cleanSpecIsReturnedUnchanged() {
        DashboardSpec spec = new DashboardSpec("T", List.of(
                widget("w1", DashboardWidget.TYPE_BAR_CHART, List.of("sum:total"), List.of())));

        assertThat(DashboardSpecRepair.repair(spec)).isSameAs(spec);
        assertThat(DashboardSpecRepair.repair(null)).isNull();
    }

    private static DashboardWidget widget(String id, String type, List<String> metrics,
                                          List<String> fields) {
        return new DashboardWidget(id, type, "Title", "entity:table", List.of("status"), metrics,
                Map.of(), fields, null, null, "status", List.of("sum_total"), null);
    }
}
