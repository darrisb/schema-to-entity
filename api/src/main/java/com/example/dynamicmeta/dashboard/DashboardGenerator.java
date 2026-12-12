package com.example.dynamicmeta.dashboard;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a question into a validated {@link DashboardSpec}. The question goes
 * to the LLM with the {@link DashboardPrompt} messages; the reply is reduced
 * to its JSON object, parsed with Jackson and validated by the
 * {@link DashboardSpecValidator}. When the first answer fails, the errors are
 * sent back for exactly one correcting turn; a second failure ends the
 * attempt with the errors. A request may also carry the current spec as
 * {@code previous}, making it a follow-up that updates that dashboard: the
 * prompt then includes the spec JSON and the follow-up rule, and a
 * structurally invalid previous spec is ignored — the question is treated as
 * a new one — rather than rejected. The LLM only ever produces a spec — the
 * numbers come later from the read-only data API, and nothing from the
 * question or the model is ever turned into SQL.
 */
public class DashboardGenerator {

    /**
     * One generation outcome: the validated spec, the errors of the last
     * failed answer (empty when it succeeded) and how many LLM turns were
     * used. {@code spec} is null when no valid spec was produced.
     */
    public record DashboardResult(DashboardSpec spec, List<String> errors, int attempts) {

        public DashboardResult {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    /** Longest question accepted; longer ones are rejected before any call. */
    static final int MAX_QUESTION_LENGTH = 500;

    private static final Logger log = LoggerFactory.getLogger(DashboardGenerator.class);
    private static final int MAX_REPLY_ERROR_LENGTH = 200;
    private static final java.util.regex.Pattern THINKING = java.util.regex.Pattern.compile(
            "<think>.*?</think>", java.util.regex.Pattern.DOTALL | java.util.regex.Pattern.CASE_INSENSITIVE);

    private final LlmChatClient client;
    private final DashboardPrompt prompt;
    private final DashboardSpecValidator validator;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Creates a generator over the given chat client, prompt and validator. */
    public DashboardGenerator(LlmChatClient client, DashboardPrompt prompt,
                              DashboardSpecValidator validator) {
        this.client = Objects.requireNonNull(client, "client");
        this.prompt = Objects.requireNonNull(prompt, "prompt");
        this.validator = Objects.requireNonNull(validator, "validator");
    }

    /**
     * Generates a dashboard for the question. A blank question, or one over
     * {@link #MAX_QUESTION_LENGTH} characters, is rejected with
     * {@link IllegalArgumentException} before the LLM is called.
     * {@link LlmChatException} propagates when the chat request itself fails.
     */
    public DashboardResult generate(String question) {
        return generate(question, null);
    }

    /**
     * Generates a dashboard, optionally refining a {@code previous} spec.
     * When a previous spec is given and passes structural validation, the
     * prompt carries it as JSON with the follow-up rule so the LLM returns
     * the complete updated spec; a structurally invalid previous spec is
     * ignored (the question is treated as a new one) rather than rejected.
     * The same question checks as {@link #generate(String)} apply.
     */
    public DashboardResult generate(String question, DashboardSpec previous) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question is required");
        }
        if (question.length() > MAX_QUESTION_LENGTH) {
            throw new IllegalArgumentException("question must be at most "
                    + MAX_QUESTION_LENGTH + " characters, found " + question.length());
        }
        String previousJson = usablePreviousSpecJson(previous);
        List<LlmChatClient.Message> messages = prompt.messages(question, previousJson);
        String firstReply = client.complete(messages);
        Attempt first = attempt(firstReply);
        if (first.isValid()) {
            log.info("Dashboard generation succeeded: question length {}, attempts 1",
                    question.length());
            return new DashboardResult(first.spec(), List.of(), 1);
        }
        DashboardResult second = retry(messages, firstReply, first.errors(), question.length());
        log.info("Dashboard generation {}: question length {}, attempts {}",
                second.spec() == null ? "failed" : "succeeded", question.length(),
                second.attempts());
        return second;
    }

    /**
     * The JSON of a previous spec the prompt may carry, or null when there is
     * none or it is structurally invalid: an invalid previous spec is ignored
     * (the question is answered as a new one), never rejected.
     */
    private String usablePreviousSpecJson(DashboardSpec previous) {
        if (previous == null) {
            return null;
        }
        if (!DashboardSpecValidator.validateStructure(previous).isValid()) {
            log.info("Ignoring structurally invalid previous dashboard spec; answering as a "
                    + "new question");
            return null;
        }
        try {
            return objectMapper.writeValueAsString(previous);
        } catch (JsonProcessingException e) {
            log.warn("Previous dashboard spec could not be serialised; answering as a new "
                    + "question: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Sends one follow-up turn carrying the first reply and its errors, and
     * reports the outcome: the corrected spec, or the errors of the second
     * answer with {@code attempts} 2.
     */
    private DashboardResult retry(List<LlmChatClient.Message> messages, String firstReply,
                                  List<String> firstErrors, int questionLength) {
        List<LlmChatClient.Message> followUp = new ArrayList<>(messages);
        followUp.add(new LlmChatClient.Message("assistant", firstReply));
        followUp.add(new LlmChatClient.Message("user", correctionRequest(firstErrors)));
        Attempt second = attempt(client.complete(followUp));
        if (second.isValid()) {
            return new DashboardResult(second.spec(), List.of(), 2);
        }
        return new DashboardResult(null, second.errors(), 2);
    }

    /** The user text of the correcting turn: every error, one per line. */
    private static String correctionRequest(List<String> errors) {
        StringBuilder text = new StringBuilder(
                "The dashboard spec had these problems:\n");
        for (String error : errors) {
            text.append("- ").append(error).append('\n');
        }
        text.append("Return the corrected JSON object only.");
        return text.toString();
    }

    /** Extracts, parses and validates one answer. */
    private Attempt attempt(String reply) {
        String json = extractJsonObject(reply);
        if (json == null) {
            return new Attempt(null, List.of("the reply contained no JSON object"));
        }
        DashboardSpec spec;
        try {
            spec = objectMapper.readValue(json, DashboardSpec.class);
        }
        catch (JsonProcessingException e) {
            return new Attempt(null, List.of("the reply was not a valid dashboard spec: "
                    + trimmed(e.getOriginalMessage())));
        }
        spec = DashboardSpecRepair.repair(spec);
        List<String> errors = validator.validate(spec).errors();
        return new Attempt(errors.isEmpty() ? spec : null, errors);
    }

    /**
     * The JSON object of a reply: everything from the first {@code '{'} to
     * the last {@code '}'}, which drops code fences and any prose around
     * them. Null when the reply holds no braces at all.
     */
    static String extractJsonObject(String reply) {
        // Reasoning models (Qwen, DeepSeek) may put their thinking before the
        // answer; braces inside it must not be mistaken for the spec.
        String text = THINKING.matcher(reply == null ? "" : reply).replaceAll("").strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return text.substring(start, end + 1);
    }

    private static String trimmed(String message) {
        String text = message == null ? "" : message.strip();
        return text.length() > MAX_REPLY_ERROR_LENGTH
                ? text.substring(0, MAX_REPLY_ERROR_LENGTH) + "…" : text;
    }

    /** One answer's outcome: a spec only when it parsed and validated clean. */
    private record Attempt(DashboardSpec spec, List<String> errors) {

        boolean isValid() {
            return spec != null;
        }
    }
}
