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
import com.example.dynamicmeta.data.DataSourceDefinitions;
import com.example.dynamicmeta.data.QueryParameterParser;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import com.example.dynamicmeta.llm.SchemaSummary;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The generator sends the prompt to a fake client, reads the JSON object out
 * of the answer, validates it against the real H2 schema and sends the
 * errors back once when the first answer fails. The validator is the real
 * one, so a spec the data API would reject fails generation.
 */
class DashboardGeneratorTests {

    private static final String URL = "jdbc:h2:mem:ste_dashboard_generate;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);
    private static final String QUESTION = "Show revenue by month.";

    /** A valid kpi spec against the seeded orders:sales entity. */
    private static final String VALID_SPEC = """
            {"title":"Revenue overview","widgets":[{"id":"w1","type":"kpi",
            "title":"Total","entity":"orders:sales","metrics":["count"],"y":["count"]}]}""";

    @TempDir
    java.nio.file.Path tempDir;

    private SourceRegistry registry;
    private DashboardPrompt prompt;
    private DashboardSpecValidator validator;
    private FakeClient client;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");
        source.setHiddenColumns(List.of());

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
        prompt = new DashboardPrompt(summary, Clock.systemUTC());
        validator = new DashboardSpecValidator(cache, new QueryParameterParser(properties));
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    @Test
    void validFirstAnswerReturnsTheSpecWithOneAttempt() {
        DashboardGenerator generator = generator(List.of(VALID_SPEC));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.spec()).isNotNull();
        assertThat(result.spec().title()).isEqualTo("Revenue overview");
        assertThat(result.spec().widgets()).hasSize(1);
        assertThat(result.errors()).isEmpty();
        assertThat(result.attempts()).isEqualTo(1);
        assertThat(client.sent).hasSize(1);
        assertThat(client.sent.get(0)).hasSize(2);
    }

    @Test
    void fencedAnswerIsReadPastTheCodeFence() {
        DashboardGenerator generator = generator(
                List.of("Here is the dashboard:\n```json\n" + VALID_SPEC + "\n```"));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.spec()).isNotNull();
        assertThat(result.attempts()).isEqualTo(1);
    }

    @Test
    void outputNameMetricAndChartFieldsAreRepairedWithoutARetry() {
        DashboardGenerator generator = generator(List.of("""
                {"title":"Sales","widgets":[{"id":"w1","type":"bar-chart",
                "title":"Total by status","entity":"orders:sales","groupBy":["status"],
                "metrics":["sum_total"],"fields":["id","status"],
                "x":"status","y":["sum_total"]}]}"""));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.errors()).isEmpty();
        assertThat(result.attempts()).isEqualTo(1);
        assertThat(result.spec().widgets().get(0).metrics()).containsExactly("sum:total");
        assertThat(result.spec().widgets().get(0).fields()).isEmpty();
    }

    @Test
    void invalidAnswerIsCorrectedOnOneRetry() {
        DashboardGenerator generator = generator(List.of(
                "{\"title\":\"\",\"widgets\":[]}", VALID_SPEC));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.spec()).isNotNull();
        assertThat(result.errors()).isEmpty();
        assertThat(result.attempts()).isEqualTo(2);
        List<LlmChatClient.Message> followUp = client.sent.get(1);
        assertThat(followUp).hasSize(4);
        assertThat(followUp.get(2).role()).isEqualTo("assistant");
        assertThat(followUp.get(2).content()).contains("\"widgets\":[]");
        assertThat(followUp.get(3).role()).isEqualTo("user");
        assertThat(followUp.get(3).content())
                .contains("spec: title is required")
                .contains("spec must have at least one widget")
                .contains("Return the corrected JSON object only.");
    }

    @Test
    void twoInvalidAnswersReturnTheLastErrors() {
        DashboardGenerator generator = generator(List.of(
                "{\"title\":\"\",\"widgets\":[]}",
                "{\"title\":\"Revenue\",\"widgets\":[{\"id\":\"w1\",\"type\":\"kpi\","
                        + "\"title\":\"Total\",\"entity\":\"billing:nope\","
                        + "\"metrics\":[\"count\"],\"y\":[\"count\"]}]}"));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.spec()).isNull();
        assertThat(result.attempts()).isEqualTo(2);
        assertThat(result.errors()).containsExactly("w1: unknown entity billing:nope");
    }

    @Test
    void answerWithoutJsonObjectIsReportedWhenItHappensTwice() {
        DashboardGenerator generator = generator(List.of("no spec here", "still nothing"));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION);

        assertThat(result.spec()).isNull();
        assertThat(result.attempts()).isEqualTo(2);
        assertThat(result.errors()).containsExactly("the reply contained no JSON object");
    }

    @Test
    void blankOrTooLongQuestionIsRejectedBeforeAnyCall() {
        DashboardGenerator generator = generator(List.of());

        assertThatThrownBy(() -> generator.generate(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("question is required");
        assertThatThrownBy(() -> generator.generate("   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("question is required");
        assertThatThrownBy(() -> generator.generate("x".repeat(501)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("question must be at most 500 characters, found 501");
        assertThat(client.sent).isEmpty();
    }

    @Test
    void followUpSendsThePreviousSpecAndTheRule() {
        DashboardGenerator generator = generator(List.of(VALID_SPEC));
        DashboardSpec previous = new DashboardSpec("Revenue overview", List.of(
                new DashboardWidget("w1", "kpi", "Total", "orders:sales", List.of(),
                        List.of("count"), Map.of(), List.of(), null, null, null,
                        List.of("count"), null)));

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION, previous);

        assertThat(result.spec()).isNotNull();
        assertThat(result.attempts()).isEqualTo(1);
        List<LlmChatClient.Message> sent = client.sent.get(0);
        assertThat(sent.get(0).role()).isEqualTo("system");
        assertThat(sent.get(0).content())
                .contains("This is a follow-up. Return the complete updated spec: keep widgets "
                        + "the user did not ask to change, with the same ids.")
                .contains("\"entity\":\"orders:sales\"");
        assertThat(sent.get(1).role()).isEqualTo("user");
        assertThat(sent.get(1).content()).isEqualTo(QUESTION);
    }

    @Test
    void structurallyInvalidPreviousSpecIsIgnoredAsANewQuestion() {
        DashboardGenerator generator = generator(List.of(VALID_SPEC));
        DashboardSpec broken = new DashboardSpec("", List.of());

        DashboardGenerator.DashboardResult result = generator.generate(QUESTION, broken);

        assertThat(result.spec()).isNotNull();
        assertThat(result.attempts()).isEqualTo(1);
        List<LlmChatClient.Message> sent = client.sent.get(0);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).content()).doesNotContain("This is a follow-up");
    }

    private DashboardGenerator generator(List<String> replies) {
        client = new FakeClient(replies);
        return new DashboardGenerator(client, prompt, validator);
    }

    /** A client that replays canned answers and remembers the messages. */
    private static final class FakeClient extends LlmChatClient {

        private final List<String> replies;
        private final List<List<LlmChatClient.Message>> sent = new ArrayList<>();

        FakeClient(List<String> replies) {
            super(RestClient.builder().build(), new SchemaToEntityProperties());
            this.replies = List.copyOf(replies);
        }

        @Override
        public String complete(List<LlmChatClient.Message> messages) {
            sent.add(List.copyOf(messages));
            return replies.get(sent.size() - 1);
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
            statement.execute("create table payments (id bigint primary key, "
                    + "paid_on date, amount numeric(10,2), status varchar(20))");
        }
    }

    @Test
    void thinkingBeforeTheAnswerIsIgnored() {
        String reply = "<think>The user wants {revenue}; maybe {a chart}.</think>\n"
                + "{\"title\": \"T\", \"widgets\": []}";

        assertThat(DashboardGenerator.extractJsonObject(reply))
                .isEqualTo("{\"title\": \"T\", \"widgets\": []}");
    }
}
