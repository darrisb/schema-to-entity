package com.example.dynamicmeta.dashboard;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.dashboard.WidgetFacts.Fact;
import com.example.dynamicmeta.data.DataSourceDefinitions;
import com.example.dynamicmeta.data.EntityNotFoundException;
import com.example.dynamicmeta.data.QueryParameterParser;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceNotFoundException;
import com.example.dynamicmeta.data.SourceRegistry;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SM-003 summarizer with a fake chat client and fake widget rows over the real
 * validator: a backed summary is kept, an invented number drops the text while
 * its facts stay, a widget the model omitted comes back with null text, the
 * whole dashboard is answered in one call that sees titles, descriptions and
 * facts but no raw rows, and an invalid spec never reaches the reader or the
 * model.
 */
class DashboardSummarizerTests {

    private static final String URL = "jdbc:h2:mem:ste_dashboard_summarizer;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    private SchemaToEntityProperties properties;
    private SchemaCache cache;
    private SourceRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");

        properties = new SchemaToEntityProperties();
        properties.setSources(Map.of("orders", source));
        properties.setDefaultPageSize(20);
        properties.setMaxPageSize(100);
        properties.setQueryTimeout(Duration.ofSeconds(15));

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    @Test
    void validSummaryIsKeptWithItsFacts() {
        FakeClient client = new FakeClient("{\"w1\":\"There were 2 sales in total.\"}");
        DashboardSummarizer summarizer = summarizer(client,
                new FakeReader(Map.of("w1", List.of(row("count", 2)))));

        DashboardSummarizer.SummaryResult result =
                summarizer.summarize(new DashboardSpec("Sales overview", List.of(kpi("w1", null))));

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
        assertThat(result.response().summaries()).containsOnlyKeys("w1");
        DashboardSummarizer.WidgetSummary summary = result.response().summaries().get("w1");
        assertThat(summary.text()).isEqualTo("There were 2 sales in total.");
        assertThat(summary.facts()).containsExactly(new Fact("value", null, new BigDecimal("2")));
    }

    @Test
    void inventedNumberDropsTheTextButKeepsTheFacts() {
        FakeClient client = new FakeClient("{\"w1\":\"There were 900 sales in total.\"}");
        DashboardSummarizer summarizer = summarizer(client,
                new FakeReader(Map.of("w1", List.of(row("count", 2)))));

        DashboardSummarizer.SummaryResult result =
                summarizer.summarize(new DashboardSpec("Sales overview", List.of(kpi("w1", null))));

        DashboardSummarizer.WidgetSummary summary = result.response().summaries().get("w1");
        assertThat(summary.text()).isNull();
        assertThat(summary.facts()).containsExactly(new Fact("value", null, new BigDecimal("2")));
    }

    @Test
    void missingWidgetIdComesBackAsNullText() {
        FakeClient client = new FakeClient("{\"w1\":\"There were 2 sales in total.\"}");
        DashboardSummarizer summarizer = summarizer(client, new FakeReader(Map.of(
                "w1", List.of(row("count", 2)),
                "w2", List.of(row("status", "paid", "count", 2), row("status", "open", "count", 1)))));

        DashboardSummarizer.SummaryResult result = summarizer.summarize(
                new DashboardSpec("Sales overview", List.of(kpi("w1", null), bar("w2", null))));

        assertThat(result.response().summaries().keySet()).containsExactly("w1", "w2");
        DashboardSummarizer.WidgetSummary missing = result.response().summaries().get("w2");
        assertThat(missing.text()).isNull();
        assertThat(missing.facts()).extracting(Fact::name)
                .contains("count_total", "count_highest", "count_points");
    }

    @Test
    void oneCallAnswersTheWholeDashboardAndSeesFactsNotRows() {
        FakeClient client = new FakeClient(
                "{\"w1\":\"There were 2 sales.\",\"w2\":\"Paid rows lead with 2 of 3.\"}");
        FakeReader reader = new FakeReader(Map.of(
                "w1", List.of(row("count", 2, "notes", "row-secret-note")),
                "w2", List.of(row("status", "paid", "count", 2), row("status", "open", "count", 1))));
        DashboardSummarizer summarizer = summarizer(client, reader);

        summarizer.summarize(new DashboardSpec("Sales overview",
                List.of(kpi("w1", "Paid invoices only"), bar("w2", "Grouped by status"))));

        assertThat(client.calls).isEqualTo(1);
        assertThat(client.lastMessages).hasSize(2);
        assertThat(client.lastMessages.get(0).role()).isEqualTo("system");
        assertThat(client.lastMessages.get(0).content())
                .contains("facts").contains("JSON object");
        String userText = client.lastMessages.get(1).content();
        assertThat(userText)
                .contains("Widget w1: Total sales")
                .contains("Description: Paid invoices only")
                .contains("Widget w2: Sales by status")
                .contains("value = 2")
                .contains("(paid)")
                .doesNotContain("row-secret-note");
    }

    @Test
    void invalidSpecIsRejectedBeforeAnyReaderOrChatCall() {
        FakeClient client = new FakeClient("{\"w1\":\"anything\"}");
        FakeReader reader = new FakeReader(Map.of());
        DashboardSummarizer summarizer = summarizer(client, reader);
        DashboardWidget unknownEntity = new DashboardWidget("w1", "kpi", "Total", "billing:nope",
                List.of(), List.of("count"), Map.of(), List.of(), null, null, null,
                List.of("count"), null);

        DashboardSummarizer.SummaryResult result = summarizer.summarize(
                new DashboardSpec("Sales overview", List.of(unknownEntity)));

        assertThat(result.isValid()).isFalse();
        assertThat(result.errors()).containsExactly("w1: unknown entity billing:nope");
        assertThat(reader.read).isEmpty();
        assertThat(client.calls).isZero();
    }

    @Test
    void widgetQueryFailureBecomesAGenericWidgetQueryException() {
        WidgetReader failing = widget -> {
            throw new SQLException("driver detail naming a table");
        };
        DashboardSummarizer summarizer = summarizer(
                new FakeClient("{\"w1\":\"There were 2 sales.\"}"), failing);

        assertThatThrownBy(() -> summarizer.summarize(
                new DashboardSpec("Sales overview", List.of(kpi("w1", null)))))
                .isInstanceOf(WidgetQueryException.class)
                .hasMessage("Widget query failed");
    }

    @Test
    void runtimeWidgetFailuresAlsoBecomeAGenericWidgetQueryException() {
        for (RuntimeException failure : List.of(
                new SourceNotFoundException("orders"),
                new EntityNotFoundException("sales"),
                new IllegalArgumentException("unknown column naming a table"),
                new IllegalStateException("related group plan changed"))) {
            WidgetReader failing = widget -> {
                throw failure;
            };
            DashboardSummarizer summarizer = summarizer(
                    new FakeClient("{\"w1\":\"There were 2 sales.\"}"), failing);

            assertThatThrownBy(() -> summarizer.summarize(
                    new DashboardSpec("Sales overview", List.of(kpi("w1", null)))))
                    .isInstanceOf(WidgetQueryException.class)
                    .hasMessage("Widget query failed")
                    .hasCause(failure);
        }
    }

    @Test
    void aReplyWithoutAJsonObjectFailsLikeTheChatDoes() {
        DashboardSummarizer summarizer = summarizer(new FakeClient("No numbers here at all."),
                new FakeReader(Map.of("w1", List.of(row("count", 2)))));

        assertThatThrownBy(() -> summarizer.summarize(
                new DashboardSpec("Sales overview", List.of(kpi("w1", null)))))
                .isInstanceOf(LlmChatException.class)
                .hasMessageContaining("summary");
    }

    private DashboardSummarizer summarizer(FakeClient client, WidgetReader reader) {
        return new DashboardSummarizer(
                new DashboardSpecValidator(cache, new QueryParameterParser(properties)),
                reader, client);
    }

    private static DashboardWidget kpi(String id, String description) {
        return new DashboardWidget(id, "kpi", "Total sales", description, "orders:sales",
                List.of(), List.of("count"), Map.of(), List.of(), null, null, null,
                List.of("count"), null);
    }

    private static DashboardWidget bar(String id, String description) {
        return new DashboardWidget(id, "bar-chart", "Sales by status", description, "orders:sales",
                List.of("status"), List.of("count"), Map.of(), List.of(), null, null, "status",
                List.of("count"), null);
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    /** A chat client that replays one canned answer and records the messages. */
    private static final class FakeClient extends LlmChatClient {

        private final String reply;
        private final List<Message> lastMessages = new ArrayList<>();
        private int calls;

        FakeClient(String reply) {
            super(RestClient.builder().build(), new SchemaToEntityProperties());
            this.reply = reply;
        }

        @Override
        public String complete(List<Message> messages) {
            calls++;
            lastMessages.clear();
            lastMessages.addAll(messages);
            return reply;
        }
    }

    /** A reader that serves canned rows per widget id and records what it read. */
    private static final class FakeReader implements WidgetReader {

        private final Map<String, List<Map<String, Object>>> rows;
        private final List<String> read = new ArrayList<>();

        FakeReader(Map<String, List<Map<String, Object>>> rows) {
            this.rows = Map.copyOf(rows);
        }

        @Override
        public List<Map<String, Object>> rows(DashboardWidget widget) {
            read.add(widget.id());
            return rows.getOrDefault(widget.id(), List.of());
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
        }
    }
}
