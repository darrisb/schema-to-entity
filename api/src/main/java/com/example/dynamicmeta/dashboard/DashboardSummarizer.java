package com.example.dynamicmeta.dashboard;

import java.sql.SQLException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.example.dynamicmeta.dashboard.WidgetFacts.Fact;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SM-003: summarizes an existing dashboard with checked numbers. The spec is
 * validated with the very validator generation uses, every widget's query then
 * runs through the read-only data service, {@link WidgetFacts} turns each
 * result into facts, and one LLM call writes one short summary per widget from
 * the facts alone — the model never sees a raw row. A summary that mentions a
 * number no fact backs is dropped ({@link SummaryNumberCheck}): its text comes
 * back null while the widget's facts stay, so the console can always show the
 * numbers that are real. Nothing from the model is ever turned into SQL, and
 * the log carries only counts, never data values.
 */
public class DashboardSummarizer {

    /** One widget's outcome: its summary text (null when dropped or absent). */
    public record WidgetSummary(String text, List<Fact> facts) {

        public WidgetSummary {
            facts = facts == null ? List.of() : List.copyOf(facts);
        }
    }

    /** The response body: a summary per widget id, in spec order. */
    public record SummaryResponse(Map<String, WidgetSummary> summaries) {
    }

    /**
     * One summary outcome: the response, or the validation errors of an
     * invalid spec. {@code response} is null only when the spec was rejected.
     */
    public record SummaryResult(SummaryResponse response, List<String> errors) {

        public SummaryResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        /** True when the spec was valid and every widget was summarized. */
        public boolean isValid() {
            return response != null;
        }
    }

    /** The instruction for the single chat call, kept in sync with the check. */
    static final String SYSTEM_TEXT = """
            You write short data summaries for a business reader. For every widget \
            listed by the user, write one or two sentences saying what its data \
            shows. Use only the facts given for that widget; round money amounts \
            sensibly (for example $8.4M for $8,420,000). Never invent a number that \
            is not backed by the facts. Return one JSON object mapping every widget \
            id to its summary text, for example {"w1": "Revenue reached $8.4M."}.\
            Return the JSON object only, no prose and no code fences.""";

    private static final Logger log = LoggerFactory.getLogger(DashboardSummarizer.class);

    private final DashboardSpecValidator validator;
    private final WidgetReader reader;
    private final LlmChatClient client;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Creates a summarizer over the generation validator, the widget reader and the chat client. */
    public DashboardSummarizer(DashboardSpecValidator validator, WidgetReader reader,
                               LlmChatClient client) {
        this.validator = Objects.requireNonNull(validator, "validator");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.client = Objects.requireNonNull(client, "client");
    }

    /**
     * Validates the spec, runs every widget query, computes the facts and asks
     * the LLM once for the whole dashboard. {@link LlmChatException}
     * propagates when the chat request fails or answers without a JSON object;
     * {@link WidgetQueryException} when one widget's query fails.
     */
    public SummaryResult summarize(DashboardSpec spec) {
        DashboardValidationResult validation = validator.validate(spec);
        if (!validation.isValid()) {
            return new SummaryResult(null, validation.errors());
        }
        Map<String, List<Fact>> facts = collectFacts(spec);
        Map<String, String> replies = parse(client.complete(messages(spec, facts)));
        Map<String, WidgetSummary> summaries = new LinkedHashMap<>();
        int dropped = 0;
        for (DashboardWidget widget : spec.widgets()) {
            List<Fact> widgetFacts = facts.get(widget.id());
            String text = replies.get(widget.id());
            if (text == null || text.isBlank()) {
                text = null;
            } else if (!SummaryNumberCheck.allNumbersBacked(text, widgetFacts,
                    questionContext(spec, widget))) {
                text = null;
                dropped++;
            }
            summaries.put(widget.id(), new WidgetSummary(text, widgetFacts));
        }
        log.info("Dashboard summary: widgets {}, summaries dropped {}",
                spec.widgets().size(), dropped);
        return new SummaryResult(new SummaryResponse(summaries), List.of());
    }

    /**
     * Text the question itself fixed for one widget: the dashboard and widget
     * titles and description, the widget's filter values and the
     * interpretation. Years and days written there ("2025", "2025-01-01") may
     * appear in a summary without being query results.
     */
    static List<String> questionContext(DashboardSpec spec, DashboardWidget widget) {
        List<String> context = new java.util.ArrayList<>();
        context.add(spec.title());
        context.add(widget.title());
        context.add(widget.description());
        context.addAll(widget.filters().values());
        DashboardInterpretation interpretation = spec.interpretation();
        if (interpretation != null) {
            context.add(interpretation.restated());
            context.add(interpretation.measure());
            context.add(interpretation.breakdown());
            context.addAll(interpretation.filters());
            context.addAll(interpretation.assumptions());
        }
        context.removeIf(Objects::isNull);
        return context;
    }

    /** Runs every widget's own query and computes its facts, in spec order. */
    private Map<String, List<Fact>> collectFacts(DashboardSpec spec) {
        Map<String, List<Fact>> byWidget = new LinkedHashMap<>();
        for (DashboardWidget widget : spec.widgets()) {
            List<Map<String, Object>> rows;
            try {
                rows = reader.rows(widget);
            } catch (SQLException | RuntimeException exception) {
                // Schema lookup, parameter parsing, relationship resolution and
                // the database itself all surface from the reader; those messages
                // may name tables or carry SQL, so the log records only a fixed
                // event and every widget execution failure is one generic 502.
                log.warn("Dashboard widget query failed");
                throw new WidgetQueryException("Widget query failed", exception);
            }
            byWidget.put(widget.id(), WidgetFacts.compute(widget, rows));
        }
        return byWidget;
    }

    /** The system instruction and the widget list with facts, as one call. */
    private static List<LlmChatClient.Message> messages(DashboardSpec spec,
                                                        Map<String, List<Fact>> facts) {
        return List.of(new LlmChatClient.Message("system", SYSTEM_TEXT),
                new LlmChatClient.Message("user", widgetsText(spec, facts)));
    }

    /** Per widget: its title, description and facts (name, label, value); no raw rows. */
    private static String widgetsText(DashboardSpec spec, Map<String, List<Fact>> facts) {
        StringBuilder text = new StringBuilder("Dashboard: ").append(spec.title()).append('\n');
        for (DashboardWidget widget : spec.widgets()) {
            text.append("\nWidget ").append(widget.id()).append(": ").append(widget.title())
                    .append('\n');
            if (widget.description() != null && !widget.description().isBlank()) {
                text.append("Description: ").append(widget.description()).append('\n');
            }
            List<Fact> widgetFacts = facts.getOrDefault(widget.id(), List.of());
            if (widgetFacts.isEmpty()) {
                text.append("Facts: none\n");
            } else {
                text.append("Facts:\n");
                for (Fact fact : widgetFacts) {
                    text.append("- ").append(fact.name());
                    if (fact.label() != null && !fact.label().isBlank()) {
                        text.append(" (").append(fact.label()).append(')');
                    }
                    text.append(" = ")
                            .append(fact.value().stripTrailingZeros().toPlainString())
                            .append('\n');
                }
            }
        }
        return text.toString();
    }

    /** The reply's widget id to summary text map; text values only. */
    private Map<String, String> parse(String reply) {
        String json = DashboardGenerator.extractJsonObject(reply);
        if (json == null) {
            throw new LlmChatException("The model did not return a summary JSON object");
        }
        JsonNode object;
        try {
            object = objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new LlmChatException("The model's summary was not valid JSON", e);
        }
        if (!object.isObject()) {
            throw new LlmChatException("The model did not return a summary JSON object");
        }
        Map<String, String> texts = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getValue().isTextual()) {
                texts.put(field.getKey(), field.getValue().asText().strip());
            }
        }
        return texts;
    }
}
