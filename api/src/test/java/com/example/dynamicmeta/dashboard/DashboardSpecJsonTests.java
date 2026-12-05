package com.example.dynamicmeta.dashboard;

import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Dashboard specs are read from LLM JSON into records, tolerating extra fields. */
class DashboardSpecJsonTests {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void exampleSpecFromInstructionsReadsIntoRecords() throws Exception {
        String json = """
                {
                  "title": "Revenue overview",
                  "widgets": [
                    { "id": "w1", "type": "kpi", "title": "Paid invoice total",
                      "description": "Sum of paid invoices; cancelled orders excluded",
                      "entity": "billing:invoices",
                      "groupBy": [],
                      "metrics": ["sum:amount", "count"],
                      "filters": { "eq.status": "paid", "gte.created_at": "2026-01-01" },
                      "sort": "created_at_month",
                      "limit": 24,
                      "y": ["sum_amount"],
                      "format": "currency" },
                    { "id": "w2", "type": "line-chart", "title": "Revenue by month",
                      "entity": "billing:invoices",
                      "groupBy": ["created_at:month"],
                      "metrics": ["sum:amount"],
                      "filters": { "eq.status": "paid" },
                      "x": "created_at_month",
                      "y": ["sum_amount"] },
                    { "id": "w3", "type": "table", "title": "Recent invoices",
                      "entity": "billing:invoices",
                      "fields": ["id", "status", "amount"] }
                  ]
                }
                """;
        DashboardSpec spec = mapper.readValue(json, DashboardSpec.class);

        assertThat(spec.title()).isEqualTo("Revenue overview");
        assertThat(spec.widgets()).hasSize(3);
        assertThat(spec.widgets().get(0).type()).isEqualTo(DashboardWidget.TYPE_KPI);
        assertThat(spec.widgets().get(0).description())
                .isEqualTo("Sum of paid invoices; cancelled orders excluded");
        assertThat(spec.widgets().get(0).entity()).isEqualTo("billing:invoices");
        assertThat(spec.widgets().get(0).metrics()).containsExactly("sum:amount", "count");
        assertThat(spec.widgets().get(0).filters())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "eq.status", "paid", "gte.created_at", "2026-01-01"));
        assertThat(spec.widgets().get(0).limit()).isEqualTo(24);
        assertThat(spec.widgets().get(0).y()).containsExactly("sum_amount");
        assertThat(spec.widgets().get(0).format()).isEqualTo(DashboardWidget.FORMAT_CURRENCY);

        assertThat(spec.widgets().get(1).type()).isEqualTo(DashboardWidget.TYPE_LINE_CHART);
        assertThat(spec.widgets().get(1).description()).isNull();
        assertThat(spec.widgets().get(1).groupBy()).containsExactly("created_at:month");
        assertThat(spec.widgets().get(1).x()).isEqualTo("created_at_month");

        assertThat(spec.widgets().get(2).type()).isEqualTo(DashboardWidget.TYPE_TABLE);
        assertThat(spec.widgets().get(2).fields()).containsExactly("id", "status", "amount");
        assertThat(spec.widgets().get(2).groupBy()).isEmpty();
        assertThat(spec.widgets().get(2).metrics()).isEmpty();
    }

    @Test
    void missingListsAndMapsBecomeEmpty() throws Exception {
        DashboardSpec spec = mapper.readValue("""
                { "widgets": [ { "id": "w1", "type": "bar-chart" } ] }
                """, DashboardSpec.class);

        assertThat(spec.title()).isNull();
        DashboardWidget widget = spec.widgets().get(0);
        assertThat(widget.groupBy()).isEmpty();
        assertThat(widget.metrics()).isEmpty();
        assertThat(widget.filters()).isEmpty();
        assertThat(widget.fields()).isEmpty();
        assertThat(widget.y()).isEmpty();
        assertThat(widget.limit()).isNull();
    }

    @Test
    void numericAndBooleanFilterValuesBecomeStrings() throws Exception {
        DashboardWidget widget = mapper.readValue("""
                { "id": "w1", "type": "kpi",
                  "filters": { "eq.year": 2026, "eq.active": true, "eq.status": "paid" } }
                """, DashboardWidget.class);

        assertThat(widget.filters())
                .containsEntry("eq.year", "2026")
                .containsEntry("eq.active", "true")
                .containsEntry("eq.status", "paid");
    }

    @Test
    void unknownPropertiesAreIgnored() throws Exception {
        DashboardSpec spec = mapper.readValue("""
                {
                  "title": "Revenue overview",
                  "language": "en",
                  "widgets": [
                    { "id": "w1", "type": "bar-chart", "explanation": "why not",
                      "confidence": 0.9 }
                  ]
                }
                """, DashboardSpec.class);

        assertThat(spec.widgets()).hasSize(1);
        assertThat(spec.widgets().get(0).id()).isEqualTo("w1");
        assertThat(spec.widgets().get(0).type()).isEqualTo(DashboardWidget.TYPE_BAR_CHART);
    }
}
