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
 * question itself. For a follow-up the system message additionally carries
 * the previous spec as JSON and the rule to return the complete updated
 * spec. The LLM never receives anything else and answers with one JSON
 * object, which {@link DashboardGenerator} validates.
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
            Filters may also use a linked table: \
            operator.fk_column->target_column (examples: \
            neq.order_id->status: cancelled, gte.order_id->order_date: \
            2025-01-01). Use this when the column you need to filter on is in \
            a linked table, for example to exclude cancelled orders or to \
            limit by the order date when summing order_items.
            Money amounts often live on a child table (order line totals on \
            order_items); sum them there and group by the parent's date with \
            fk->date:month.""";

    /**
     * The rule sent with a follow-up: the answer is the whole updated
     * dashboard, and unchanged widgets keep their ids so callers can map
     * the new spec back onto what they already show.
     */
    static final String FOLLOW_UP_RULE = """
            This is a follow-up. Return the complete updated spec: keep widgets \
            the user did not ask to change, with the same ids.""";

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
        return messages(question, null);
    }

    /**
     * The two chat messages for a question that refines an existing
     * dashboard: the system message adds the follow-up rule and the
     * previous spec as JSON to the regular system text; a null previous
     * spec is a new question and produces the plain messages.
     */
    public List<LlmChatClient.Message> messages(String question, String previousSpecJson) {
        return List.of(new LlmChatClient.Message("system",
                        previousSpecJson == null
                                ? systemText() : followUpSystemText(previousSpecJson)),
                new LlmChatClient.Message("user", question));
    }

    /** The system text of a follow-up turn: the regular system text, the
     * follow-up rule and the previous spec to update as JSON. */
    public String followUpSystemText(String previousSpecJson) {
        return systemText() + "\n" + FOLLOW_UP_RULE + "\n"
                + "The current dashboard spec to update:\n" + previousSpecJson + "\n";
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
