package com.example.dynamicmeta.dashboard;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

import com.example.dynamicmeta.llm.SchemaSummary;

/**
 * Builds the two chat messages that ask the LLM for a dashboard spec. The
 * system message carries the spec format, the output rules and the compact
 * schema summary of every configured source; the user message is the
 * question itself. The LLM never receives anything else and answers with one
 * JSON object, which {@link DashboardGenerator} validates.
 */
public final class DashboardPrompt {

    /**
     * The dashboard spec format (version 1) the answer must follow, exactly
     * as the product defines it: one example widget with every field.
     */
    static final String SPEC_FORMAT = """
            {
              "title": "Revenue overview",
              "widgets": [
                { "id": "w1", "type": "kpi" | "bar-chart" | "line-chart" | "table", "title": "Revenue by month",
                  "description": "Paid invoices only, cancelled orders excluded",
                  "entity": "billing:invoices",
                  "groupBy": ["created_at:month"],
                  "metrics": ["sum:amount", "count"],
                  "filters": { "eq.status": "paid", "gte.created_at": "2026-01-01" },
                  "fields": ["id", "status", "amount"],
                  "sort": "created_at_month",
                  "limit": 24,
                  "x": "created_at_month",
                  "y": ["sum_amount"],
                  "format": "number" | "currency" | "percent" }
              ]
            }""";

    private static final String RULES = """
            Output names follow the aggregate endpoint: a bucket group is \
            column_bucket (created_at_month), a metric is function_column \
            (sum_amount), plain count is count.
            Return only one JSON object, no prose, no code fences.
            Use only entities, columns and relationships listed below.
            Never invent numbers.
            Give every widget a description of one or two sentences saying what it \
            measures and which rows are included or excluded (for example cancelled \
            orders excluded). Do not put numbers in descriptions.
            Prefer line-chart for values over time, bar-chart for comparing \
            categories, kpi for single totals, table for lists.
            Use date buckets (column:month) for time questions.
            To group by a value stored in a linked table, write \
            fk_column->target_column in groupBy (example: department_id->name); \
            the output name is fk_column_target_column. Use it to show names \
            instead of ids.
            Money amounts often live on a child table (order line totals on \
            order_items); sum them there and group by the parent's date with \
            fk->date:month.""";

    private final SchemaSummary summary;
    private final Clock clock;

    /**
     * Creates a prompt builder that summarises every configured source with
     * the given summary and stamps the system message with today's date read
     * from the clock.
     */
    public DashboardPrompt(SchemaSummary summary, Clock clock) {
        this.summary = Objects.requireNonNull(summary, "summary");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The system message and the question as the two chat messages. */
    public List<LlmChatClient.Message> messages(String question) {
        return List.of(new LlmChatClient.Message("system", systemText()),
                new LlmChatClient.Message("user", question));
    }

    /**
     * The system text: the spec format, the output rules, today's date and
     * the schema summary text of all sources. The summary lists only cached,
     * visible schema metadata — sampled distinct values are never included.
     */
    public String systemText() {
        return "You design dashboards for a read-only data API. The user asks a "
                + "question; answer with one dashboard spec.\n"
                + "The dashboard spec format (version 1):\n" + SPEC_FORMAT + "\n"
                + RULES + "\n"
                + "Today is " + LocalDate.now(clock) + ".\n"
                + "Schema summary of every configured source:\n"
                + summary.text(summary.summarize(null, false));
    }
}
