package com.example.dynamicmeta.dashboard;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.dynamicmeta.SchemaToEntityProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Small client for an OpenAI-compatible chat completions endpoint (llama.cpp
 * server, vLLM, Ollama, OpenAI). It sends the given messages and returns the
 * assistant text. Every request asks for a JSON object response, because the
 * callers parse the answer as a dashboard spec; servers that reject
 * {@code response_format} are retried once without it.
 */
public class LlmChatClient {

    /** One chat message: a role such as {@code "system"} or {@code "user"} and its text. */
    public record Message(String role, String content) {
    }

    private static final double TEMPERATURE = 0.1;
    private static final int MAX_ERROR_BODY_LENGTH = 200;

    private final RestClient restClient;
    private final String model;
    private final String apiKey;
    private final boolean disableThinking;
    private final long timeoutSeconds;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Builds a client from the {@code schema-to-entity.dashboard-llm-*} properties. */
    public LlmChatClient(SchemaToEntityProperties properties) {
        this(defaultRestClient(properties), properties);
    }

    /** Override constructor: the RestClient already carries the base URL and timeouts. */
    LlmChatClient(RestClient restClient, SchemaToEntityProperties properties) {
        this.restClient = restClient;
        this.model = blankToNull(properties.getDashboardLlmModel());
        this.apiKey = blankToNull(properties.getDashboardLlmApiKey());
        this.disableThinking = properties.isDashboardLlmDisableThinking();
        this.timeoutSeconds = properties.getDashboardLlmTimeout().toSeconds();
    }

    /**
     * A RestClient pointed at the configured chat completions server with the
     * configured timeout applied to connects and reads.
     */
    private static RestClient defaultRestClient(SchemaToEntityProperties properties) {
        Duration timeout = properties.getDashboardLlmTimeout();
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) Math.min(timeout.toMillis(), Integer.MAX_VALUE));
        requestFactory.setReadTimeout((int) Math.min(timeout.toMillis(), Integer.MAX_VALUE));
        return RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(properties.getDashboardLlmUrl())
                .build();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Sends the messages and returns the assistant text of the first choice. */
    public String complete(List<Message> messages) {
        return complete(messages, true);
    }

    private String complete(List<Message> messages, boolean withResponseFormat) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (model != null) {
            body.put("model", model);
        }
        body.put("messages", messages.stream()
                .map(message -> Map.of("role", message.role(), "content", message.content()))
                .toList());
        body.put("temperature", TEMPERATURE);
        if (withResponseFormat) {
            body.put("response_format", Map.of("type", "json_object"));
        }
        if (disableThinking) {
            body.put("chat_template_kwargs", Map.of("enable_thinking", false));
        }
        String response;
        try {
            response = restClient.post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> {
                        if (apiKey != null) {
                            headers.setBearerAuth(apiKey);
                        }
                    })
                    .body(body)
                    .retrieve()
                    .body(String.class);
        }
        catch (RestClientResponseException e) {
            if (withResponseFormat && e.getStatusCode().value() == 400
                    && e.getResponseBodyAsString().contains("response_format")) {
                return complete(messages, false);
            }
            throw new LlmChatException(
                    failureMessage(e.getStatusCode(), e.getResponseBodyAsString()), e);
        }
        catch (RestClientException e) {
            if (causedByTimeout(e)) {
                // A read timeout surfaces mid-body as an "error while extracting
                // response" message that names no timeout; say what happened.
                throw new LlmChatException("The model did not answer within " + timeoutSeconds
                        + " seconds. Large questions on a local model can take longer: raise"
                        + " DASHBOARD_LLM_TIMEOUT, or set DASHBOARD_LLM_DISABLE_THINKING=true"
                        + " for a reasoning model.", e);
            }
            throw new LlmChatException("LLM chat request failed: " + e.getMessage(), e);
        }
        return extractContent(response);
    }

    private static boolean causedByTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private String extractContent(String response) {
        if (response == null || response.isBlank()) {
            throw new LlmChatException("LLM chat response was empty");
        }
        JsonNode content;
        try {
            content = objectMapper.readTree(response)
                    .path("choices")
                    .path(0)
                    .path("message")
                    .path("content");
        }
        catch (JsonProcessingException e) {
            throw new LlmChatException("LLM chat response was not valid JSON", e);
        }
        if (content.isMissingNode() || !content.isTextual()) {
            throw new LlmChatException("LLM chat response contained no assistant content");
        }
        return content.asText();
    }

    /**
     * Short failure text: the status and a trimmed response body, with the API
     * key redacted so a message can never leak it.
     */
    private String failureMessage(HttpStatusCode status, String body) {
        String text = body == null ? "" : body.strip();
        if (text.length() > MAX_ERROR_BODY_LENGTH) {
            text = text.substring(0, MAX_ERROR_BODY_LENGTH) + "…";
        }
        if (apiKey != null) {
            text = text.replace(apiKey, "***");
        }
        return "LLM chat request failed: HTTP " + status.value()
                + (text.isEmpty() ? "" : ": " + text);
    }
}
