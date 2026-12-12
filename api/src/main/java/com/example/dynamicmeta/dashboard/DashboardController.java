package com.example.dynamicmeta.dashboard;

import java.util.Map;
import java.util.LinkedHashMap;

import com.example.dynamicmeta.SchemaToEntityProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ask-a-question endpoints: turns a natural-language question into a validated
 * dashboard spec, and summarizes an existing spec's widgets with checked
 * numbers. The LLM answers with a spec and with summary text only — every
 * number a widget shows comes from the normal read-only data API.
 */
@RestController
@RequestMapping("/api/dashboards")
public final class DashboardController {

    private static final Logger log = LoggerFactory.getLogger(DashboardController.class);

    /** Reads only the optional {@code previous} spec of a request body. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DashboardGenerator generator;
    private final DashboardSummarizer summarizer;
    private final SchemaToEntityProperties properties;

    public DashboardController(DashboardGenerator generator, DashboardSummarizer summarizer,
                               SchemaToEntityProperties properties) {
        this.generator = generator;
        this.summarizer = summarizer;
        this.properties = properties;
    }

    /**
     * The request body: the question to answer with a dashboard, and the
     * optional current spec to refine. A follow-up sends {@code previous}; it
     * stays a JSON tree here so a malformed one cannot reject the request, and
     * like a structurally invalid one it is ignored and the question treated
     * as new.
     */
    public record GenerateRequest(String question, JsonNode previous) {
    }

    /** The request body: the spec whose widgets should be summarized. */
    public record SummaryRequest(DashboardSpec spec) {
    }

    /**
     * Generates the dashboard: {@code 200} with the result when a valid spec
     * was produced, {@code 422} with the errors and the attempt count when
     * the LLM could not, {@code 502} when the chat request itself failed and
     * {@code 400} for a blank or oversized question. A request carrying a
     * valid {@code previous} spec is a follow-up whose answer updates that
     * dashboard; an invalid one is ignored and the question answered as new.
     */
    @PostMapping("/generate")
    public ResponseEntity<?> generate(@RequestBody GenerateRequest request) {
        DashboardGenerator.DashboardResult result =
                generator.generate(request.question(), previousSpec(request.previous()));
        if (result.spec() != null) {
            return ResponseEntity.ok(result);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("errors", result.errors());
        body.put("attempts", result.attempts());
        body.put("reason", FailureReason.from(result.errors()));
        if (!result.missingLinks().isEmpty()) {
            body.put("missingLinks", generator.candidates(result.missingLinks()));
        }
        return ResponseEntity.unprocessableEntity().body(body);
    }

    /**
     * The previous spec a request carries, or null when there is none or the
     * node is not a dashboard spec at all. A previous that cannot be read as a
     * spec is ignored — the question is answered as a new one — exactly like
     * the structurally invalid one the generator already drops, so a malformed
     * spec can never reject the question itself.
     */
    private static DashboardSpec previousSpec(JsonNode previous) {
        if (previous == null || !previous.isObject()) {
            return null;
        }
        try {
            return MAPPER.treeToValue(previous, DashboardSpec.class);
        } catch (JsonProcessingException | RuntimeException e) {
            log.info("Ignoring previous dashboard spec that is not a spec; answering as a new "
                    + "question: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Summarizes an existing dashboard: validates the spec with the generation
     * validator, runs every widget query through the read-only data service and
     * asks the LLM once for one short summary per widget, kept only when every
     * number it mentions is backed by that widget's facts. {@code 200} with the
     * summaries ({@code text} null when a summary was dropped or missing),
     * {@code 422} with the errors for an invalid spec, {@code 502} when the
     * chat request or a widget query failed and {@code 404} while
     * {@code dashboard-summaries-enabled} is false.
     */
    @PostMapping("/summary")
    public ResponseEntity<?> summarize(@RequestBody SummaryRequest request) {
        if (!properties.isDashboardSummariesEnabled()) {
            return ResponseEntity.notFound().build();
        }
        DashboardSummarizer.SummaryResult result = summarizer.summarize(request.spec());
        if (result.isValid()) {
            return ResponseEntity.ok(result.response());
        }
        return ResponseEntity.unprocessableEntity().body(Map.of("errors", result.errors()));
    }

    @ExceptionHandler(LlmChatException.class)
    ResponseEntity<Map<String, String>> badGateway(LlmChatException exception) {
        return ResponseEntity.status(502).body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(WidgetQueryException.class)
    ResponseEntity<Map<String, String>> widgetQueryFailure(WidgetQueryException exception) {
        return ResponseEntity.status(502).body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }
}
