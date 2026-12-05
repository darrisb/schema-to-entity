package com.example.dynamicmeta.dashboard;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ask-a-question endpoint: turns a natural-language question into a validated
 * dashboard spec. The LLM answers with a spec only — every number a widget
 * shows later comes from the normal read-only data API.
 */
@RestController
@RequestMapping("/api/dashboards")
public final class DashboardController {

    private final DashboardGenerator generator;

    public DashboardController(DashboardGenerator generator) {
        this.generator = generator;
    }

    /** The request body: the question to answer with a dashboard. */
    public record GenerateRequest(String question) {
    }

    /**
     * Generates the dashboard: {@code 200} with the result when a valid spec
     * was produced, {@code 422} with the errors and the attempt count when
     * the LLM could not, {@code 502} when the chat request itself failed and
     * {@code 400} for a blank or oversized question.
     */
    @PostMapping("/generate")
    public ResponseEntity<?> generate(@RequestBody GenerateRequest request) {
        DashboardGenerator.DashboardResult result = generator.generate(request.question());
        if (result.spec() != null) {
            return ResponseEntity.ok(result);
        }
        return ResponseEntity.unprocessableEntity().body(Map.of(
                "errors", result.errors(), "attempts", result.attempts()));
    }

    @ExceptionHandler(LlmChatException.class)
    ResponseEntity<Map<String, String>> badGateway(LlmChatException exception) {
        return ResponseEntity.status(502).body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }
}
