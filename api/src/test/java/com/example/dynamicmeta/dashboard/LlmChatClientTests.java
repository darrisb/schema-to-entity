package com.example.dynamicmeta.dashboard;

import java.util.List;

import com.example.dynamicmeta.SchemaToEntityProperties;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The client sends the documented request shape (model when configured,
 * messages, low temperature, JSON response format, Bearer key when
 * configured) and surfaces the assistant text, mapping transport and shape
 * problems to {@link LlmChatException} without leaking the API key.
 */
class LlmChatClientTests {

    private static final String RESPONSE_JSON = """
            {"choices":[{"message":{"role":"assistant",
            "content":"{\\"title\\":\\"Revenue overview\\"}"}}]}
            """;
    private static final String CONTENT = "{\"title\":\"Revenue overview\"}";
    private static final List<LlmChatClient.Message> MESSAGES = List.of(
            new LlmChatClient.Message("system", "You output JSON."),
            new LlmChatClient.Message("user", "Show revenue by month."));

    private MockRestServiceServer server;

    private LlmChatClient client(String model, String apiKey) {
        return client(model, apiKey, false);
    }

    private LlmChatClient client(String model, String apiKey, boolean disableThinking) {
        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setDashboardLlmModel(model);
        properties.setDashboardLlmApiKey(apiKey);
        properties.setDashboardLlmDisableThinking(disableThinking);
        RestClient.Builder builder = RestClient.builder();
        this.server = MockRestServiceServer.bindTo(builder).build();
        return new LlmChatClient(builder.build(), properties);
    }

    @Test
    void sendsConfiguredBodyAndHeadersAndReturnsContent() {
        LlmChatClient client = client("llama3", "sk-test");
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer sk-test"))
                .andExpect(jsonPath("$.model").value("llama3"))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[0].content").value("You output JSON."))
                .andExpect(jsonPath("$.messages[1].role").value("user"))
                .andExpect(jsonPath("$.messages[1].content").value("Show revenue by month."))
                .andExpect(jsonPath("$.temperature").value(0.1))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andRespond(withSuccess(RESPONSE_JSON, MediaType.APPLICATION_JSON));

        String content = client.complete(MESSAGES);

        assertThat(content).isEqualTo(CONTENT);
        server.verify();
    }

    @Test
    void omitsModelFieldAndAuthorizationHeaderWhenUnset() {
        LlmChatClient client = client("", "");
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(jsonPath("$.model").doesNotExist())
                .andExpect(jsonPath("$.temperature").value(0.1))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andRespond(withSuccess(RESPONSE_JSON, MediaType.APPLICATION_JSON));

        assertThat(client.complete(MESSAGES)).isEqualTo(CONTENT);
        server.verify();
    }

    @Test
    void serverErrorThrowsExceptionWithoutLeakingApiKey() {
        LlmChatClient client = client("llama3", "sk-secret");
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.complete(MESSAGES))
                .isInstanceOf(LlmChatException.class)
                .hasMessageContaining("HTTP 500")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("sk-secret"));
        server.verify();
    }

    @Test
    void rejectedResponseFormatRetriesOnceWithoutIt() {
        LlmChatClient client = client("llama3", "sk-test");
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andRespond(withBadRequest()
                        .body("{\"error\":{\"message\":\"response_format is not supported\"}}"));
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.response_format").doesNotExist())
                .andExpect(jsonPath("$.model").value("llama3"))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andRespond(withSuccess(RESPONSE_JSON, MediaType.APPLICATION_JSON));

        assertThat(client.complete(MESSAGES)).isEqualTo(CONTENT);
        server.verify();
    }

    @Test
    void responseWithoutChoicesThrowsException() {
        LlmChatClient client = client("llama3", "sk-test");
        server.expect(requestTo("/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.complete(MESSAGES))
                .isInstanceOf(LlmChatException.class)
                .hasMessageContaining("no assistant content");
        server.verify();
    }

    @Test
    void disableThinkingSendsChatTemplateKwargs() {
        LlmChatClient client = client("", "", true);
        server.expect(requestTo("/chat/completions"))
                .andExpect(jsonPath("$.chat_template_kwargs.enable_thinking").value(false))
                .andRespond(withSuccess(RESPONSE_JSON, MediaType.APPLICATION_JSON));

        assertThat(client.complete(MESSAGES)).isEqualTo(CONTENT);
        server.verify();
    }

    @Test
    void thinkingIsLeftAloneByDefault() {
        LlmChatClient client = client("", "");
        server.expect(requestTo("/chat/completions"))
                .andExpect(jsonPath("$.chat_template_kwargs").doesNotExist())
                .andRespond(withSuccess(RESPONSE_JSON, MediaType.APPLICATION_JSON));

        client.complete(MESSAGES);
        server.verify();
    }

    @Test
    void readTimeoutExplainsWhatHappened() {
        LlmChatClient client = client("", "");
        server.expect(requestTo("/chat/completions"))
                .andRespond(request -> {
                    throw new java.net.SocketTimeoutException("Read timed out");
                });

        assertThatThrownBy(() -> client.complete(MESSAGES))
                .isInstanceOf(LlmChatException.class)
                .hasMessageContaining("did not answer within 300 seconds")
                .hasMessageContaining("DASHBOARD_LLM_TIMEOUT");
    }
}
