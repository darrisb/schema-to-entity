package com.example.dynamicmeta.dashboard;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.data.DataQueryService;
import com.example.dynamicmeta.data.DataSourceDefinitions;
import com.example.dynamicmeta.data.QueryParameterParser;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceNotFoundException;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import com.example.dynamicmeta.llm.SchemaSummary;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Status codes of the dashboard endpoints, driven by a fake chat client
 * against the real generator, summarizer and validator: the result when the
 * LLM produced a valid spec, 422 with the errors when it could not, 502 when
 * the chat request failed, 400 for a bad question, and for summaries the
 * 404-when-disabled gate, the checked 200 and the dropped invented number.
 */
class DashboardControllerTests {

    private static final String URL = "jdbc:h2:mem:ste_dashboard_controller;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    private static final String VALID_SPEC = """
            {"title":"Revenue overview","widgets":[{"id":"w1","type":"kpi",
            "title":"Total","entity":"orders:sales","metrics":["count"],"y":["count"]}]}""";
    private static final String INVALID_SPEC = """
            {"title":"Revenue","widgets":[{"id":"w1","type":"kpi",
            "title":"Total","entity":"billing:nope","metrics":["count"],"y":["count"]}]}""";

    @TempDir
    java.nio.file.Path tempDir;

    private SourceRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");

        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setSources(Map.of("orders", source));
        properties.setDefaultPageSize(20);
        properties.setMaxPageSize(100);
        properties.setQueryTimeout(Duration.ofSeconds(15));

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        SchemaCache cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
        SchemaSummary summary = new SchemaSummary(new SchemaGraphBuilder(registry, cache),
                new OverlayStore(tempDir.resolve("overlay.json")), cache, registry, properties);
        this.properties = properties;
        this.summary = summary;
        this.cache = cache;
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    private SchemaToEntityProperties properties;
    private SchemaSummary summary;
    private SchemaCache cache;

    @Test
    void validResultIsReturnedWithOk() throws Exception {
        mvc(new FakeClient(List.of(VALID_SPEC)))
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"Show revenue by month."}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.title").value("Revenue overview"))
                .andExpect(jsonPath("$.errors").isEmpty())
                .andExpect(jsonPath("$.attempts").value(1));
    }

    @Test
    void failedGenerationIsUnprocessableWithTheErrors() throws Exception {
        mvc(new FakeClient(List.of("{\"title\":\"\",\"widgets\":[]}", INVALID_SPEC)))
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"Show revenue by month."}"""))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.spec").doesNotExist())
                .andExpect(jsonPath("$.errors[0]").value("w1: unknown entity billing:nope"))
                .andExpect(jsonPath("$.reason").value("The question needs a table this data does not have."))
                .andExpect(jsonPath("$.attempts").value(2));
    }

    @Test
    void chatFailureIsBadGateway() throws Exception {
        mvc(new FakeClient(List.of()) {
            @Override
            public String complete(List<LlmChatClient.Message> messages) {
                throw new LlmChatException("LLM chat request failed: HTTP 500");
            }
        })
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"Show revenue by month."}"""))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("LLM chat request failed: HTTP 500"));
    }

    @Test
    void blankQuestionIsBadRequest() throws Exception {
        mvc(new FakeClient(List.of(VALID_SPEC)))
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"   "}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("question is required"));
    }

    @Test
    void missingQuestionIsBadRequest() throws Exception {
        mvc(new FakeClient(List.of(VALID_SPEC)))
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("question is required"));
    }

    @Test
    void summaryIsNotFoundWhileDisabled() throws Exception {
        // dashboard-summaries-enabled defaults to false
        mvc(new FakeClient(List.of()))
                .perform(post("/api/dashboards/summary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spec\":" + VALID_SPEC + "}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void summaryRejectsAnInvalidSpec() throws Exception {
        properties.setDashboardSummariesEnabled(true);
        mvc(new FakeClient(List.of()))
                .perform(post("/api/dashboards/summary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spec\":" + INVALID_SPEC + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errors[0]").value("w1: unknown entity billing:nope"));
    }

    @Test
    void summaryRunsTheWidgetAndKeepsABackedText() throws Exception {
        properties.setDashboardSummariesEnabled(true);
        mvc(new FakeClient(List.of("{\"w1\":\"There were 2 sales in total.\"}")))
                .perform(post("/api/dashboards/summary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spec\":" + VALID_SPEC + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summaries.w1.text").value("There were 2 sales in total."))
                .andExpect(jsonPath("$.summaries.w1.facts[0].name").value("value"))
                .andExpect(jsonPath("$.summaries.w1.facts[0].value").value(2));
    }

    @Test
    void summaryWithAnInventedNumberIsDroppedButItsFactsStay() throws Exception {
        properties.setDashboardSummariesEnabled(true);
        mvc(new FakeClient(List.of("{\"w1\":\"There were 900 sales in total.\"}")))
                .perform(post("/api/dashboards/summary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spec\":" + VALID_SPEC + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summaries.w1.text").value(nullValue()))
                .andExpect(jsonPath("$.summaries.w1.facts[0].value").value(2));
    }

    @Test
    void widgetQueryFailureIsAGenericBadGateway() throws Exception {
        properties.setDashboardSummariesEnabled(true);
        WidgetReader failing = widget -> {
            throw new SourceNotFoundException("orders");
        };
        mvc(new FakeClient(List.of("{\"w1\":\"There were 2 sales.\"}")), failing)
                .perform(post("/api/dashboards/summary")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spec\":" + VALID_SPEC + "}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("Widget query failed"));
    }

    @Test
    void validPreviousSpecTurnsTheRequestIntoAFollowUp() throws Exception {
        FakeClient client = new FakeClient(List.of(VALID_SPEC));
        mvc(client)
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"make it quarterly","previous":{"title":"Monthly \
                                revenue","widgets":[{"id":"w1","type":"kpi","title":"Total",\
                                "entity":"orders:sales","metrics":["count"],"y":["count"]}]}}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.title").value("Revenue overview"));
        assertThat(client.sent.get(0).get(0).content())
                .contains("This is a follow-up")
                .contains("Monthly revenue");
    }

    @Test
    void structurallyInvalidPreviousSpecIsIgnoredNotRejected() throws Exception {
        FakeClient client = new FakeClient(List.of(VALID_SPEC));
        mvc(client)
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"add refunds","previous":{"title":"","widgets":[]}}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.title").value("Revenue overview"));
        assertThat(client.sent.get(0).get(0).content()).doesNotContain("This is a follow-up");
    }

    @Test
    void previousSpecThatCannotBeBoundIsIgnoredNotRejected() throws Exception {
        FakeClient client = new FakeClient(List.of(VALID_SPEC));
        mvc(client)
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"add refunds","previous":{"title":"Expenses",\
                                "widgets":[null]}}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.title").value("Revenue overview"));
        assertThat(client.sent.get(0).get(0).content()).doesNotContain("This is a follow-up");
    }

    @Test
    void previousSpecThatIsNotAnObjectIsIgnoredNotRejected() throws Exception {
        FakeClient client = new FakeClient(List.of(VALID_SPEC));
        mvc(client)
                .perform(post("/api/dashboards/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"add refunds","previous":"revenue by month"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.spec.title").value("Revenue overview"));
        assertThat(client.sent.get(0).get(0).content()).doesNotContain("This is a follow-up");
    }

    private MockMvc mvc(LlmChatClient client) {
        DataQueryService dataQueryService = new DataQueryService(registry, cache,
                new QueryParameterParser(properties), properties);
        return mvc(client, WidgetReader.through(dataQueryService));
    }

    private MockMvc mvc(LlmChatClient client, WidgetReader reader) {
        DashboardGenerator generator = new DashboardGenerator(client,
                new DashboardPrompt(summary, Clock.systemUTC()),
                new DashboardSpecValidator(cache, new QueryParameterParser(properties)));
        DashboardSummarizer summarizer = new DashboardSummarizer(
                new DashboardSpecValidator(cache, new QueryParameterParser(properties)),
                reader, client);
        return MockMvcBuilders.standaloneSetup(
                new DashboardController(generator, summarizer, properties)).build();
    }

    /** A chat client that replays canned answers, records the messages and fails on demand. */
    private static class FakeClient extends LlmChatClient {

        private final List<String> replies;
        private final List<List<LlmChatClient.Message>> sent = new ArrayList<>();

        FakeClient(List<String> replies) {
            super(RestClient.builder().build(), new SchemaToEntityProperties());
            this.replies = List.copyOf(replies);
        }

        private int calls;

        @Override
        public String complete(List<LlmChatClient.Message> messages) {
            sent.add(List.copyOf(messages));
            return replies.get(calls++);
        }
    }

    private static void seed() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(URL);
        dataSource.setUser("sa");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table sales (id bigint primary key, "
                    + "status varchar(20), total numeric(10,2))");
            statement.execute("insert into sales (id, status, total) values "
                    + "(1, 'paid', 10.50), (2, 'paid', 20.50)");
        }
    }
}
