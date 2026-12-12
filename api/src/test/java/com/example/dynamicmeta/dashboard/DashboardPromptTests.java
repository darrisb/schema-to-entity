package com.example.dynamicmeta.dashboard;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.data.DataSourceDefinitions;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The prompt carries the spec format and every output rule, today's date
 * from the injected clock and the schema summary text of all sources; the
 * question itself is the user message.
 */
class DashboardPromptTests {

    private static final String URL = "jdbc:h2:mem:ste_dashboard_prompt;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);
    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-12-04T10:15:00Z"), ZoneOffset.UTC);

    @TempDir
    java.nio.file.Path tempDir;

    private SourceRegistry registry;
    private DashboardPrompt prompt;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");

        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setSources(Map.of("billing", source));

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        SchemaCache cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
        SchemaSummary summary = new SchemaSummary(new SchemaGraphBuilder(registry, cache),
                new OverlayStore(tempDir.resolve("overlay.json")), cache, registry, properties);
        prompt = new DashboardPrompt(summary, CLOCK);
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    @Test
    void systemTextContainsTheSpecFormatRulesTodayAndSummary() {
        String system = prompt.systemText();

        assertThat(system)
                .contains("\"title\": \"Revenue overview\"")
                .contains("Output names follow the aggregate endpoint")
                .contains("Return only one JSON object, no prose, no code fences.")
                .contains("Use only entities, columns and relationships listed below.")
                .contains("Never invent numbers.")
                .contains("Prefer line-chart for values over time, bar-chart for comparing "
                        + "categories, kpi for single totals, table for lists.")
                .contains("Use date buckets (column:month) for time questions.")
                .contains("Write metrics in the input form function:column (sum:line_total)")
                .contains("fields is only for table widgets")
                .contains("Today is 2026-12-04.")
                .contains("billing:invoices (table")
                .contains("columns: ");
    }

    @Test
    void systemTextCarriesTheRelatedGroupRules() {
        String system = prompt.systemText();

        assertThat(system)
                .contains("To group by a value stored in a linked table, write "
                        + "fk_column->target_column in groupBy (example: department_id->name); "
                        + "the output name is fk_column_target_column. Use it to show names "
                        + "instead of ids.")
                .contains("Money amounts often live on a child table (order line totals on "
                        + "order_items); sum them there and group by the parent's date with "
                        + "fk->date:month.")
                .contains("For example, for gross sales by customer region, start from "
                        + "order_items, use metric sum:line_total, and group by "
                        + "order_id->customer_id->region; this follows order_items -> orders -> "
                        + "customers.");
    }

    @Test
    void systemTextCarriesTheRelatedFilterRule() {
        String system = prompt.systemText();

        assertThat(system)
                .contains("Filters may also use a linked table: operator.fk_column->target_column"
                        + " (examples: neq.order_id->status: cancelled,"
                        + " gte.order_id->order_date: 2025-01-01). Use this when the column you"
                        + " need to filter on is in a linked table, for example to exclude"
                        + " cancelled orders or to limit by the order date when summing"
                        + " order_items.")
                .contains("The same chain works in filters, for example "
                        + "eq.order_id->customer_id->region: West. Follow links only as listed "
                        + "in the schema summary for each table.")
                .contains("Proposed links are marked as needing confirmation: use a proposed "
                        + "link only when the question cannot be answered without it; the user "
                        + "will be asked to confirm it.");
    }

    @Test
    void systemTextCarriesTheDescriptionRule() {
        String system = prompt.systemText();

        // Every widget carries a description field in the example spec, and
        // the rules say what it must say and must not contain.
        assertThat(system)
                .contains("\"description\":")
                .contains("Give every widget a description of one or two sentences saying "
                        + "what it measures and which rows are included or excluded (for "
                        + "example cancelled orders excluded). Do not put numbers in "
                        + "descriptions.");
    }

    @Test
    void summaryListsUsableLinksWithTheirTargetColumns() {
        String system = prompt.systemText();

        // The declared foreign key is listed with the target entity and its
        // columns, so the LLM can group invoices by a department value.
        assertThat(system)
                .contains("links: department_id -> billing:departments (id, name)")
                .contains("id <- billing:invoices.department_id");
    }

    @Test
    void questionIsTheUserMessageAfterTheSystemMessage() {
        List<LlmChatClient.Message> messages = prompt.messages("Show revenue by month.");

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).role()).isEqualTo("system");
        assertThat(messages.get(0).content()).isEqualTo(prompt.systemText());
        assertThat(messages.get(1).role()).isEqualTo("user");
        assertThat(messages.get(1).content()).isEqualTo("Show revenue by month.");
    }

    @Test
    void followUpCarriesThePreviousSpecAndTheRuleInTheSystemMessage() {
        String previousJson = "{\"title\":\"Revenue overview\",\"widgets\":[]}";

        List<LlmChatClient.Message> messages = prompt.messages("add refunds", previousJson);

        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).role()).isEqualTo("system");
        assertThat(messages.get(0).content())
                .startsWith(prompt.systemText())
                .contains("This is a follow-up. Return the complete updated spec: keep widgets "
                        + "the user did not ask to change, with the same ids.")
                .contains("The current dashboard spec to update:")
                .contains(previousJson);
        assertThat(messages.get(1).role()).isEqualTo("user");
        assertThat(messages.get(1).content()).isEqualTo("add refunds");
    }

    @Test
    void systemTextCarriesTheInterpretationFirstInTheFormat() {
        String system = prompt.systemText();

        // The format shows the interpretation block before the widget list,
        // naming every field, and the rule tells the model to fill it first.
        assertThat(system)
                .contains("\"interpretation\": {")
                .contains("\"restated\"")
                .contains("\"measure\"")
                .contains("\"from\"")
                .contains("\"breakdown\"")
                .contains("\"assumptions\"");
        assertThat(system.indexOf("\"interpretation\""))
                .isLessThan(system.indexOf("\"widgets\""));
        assertThat(system)
                .contains("Fill interpretation BEFORE widgets: restate the question in one "
                        + "plain sentence, name the measure (function and column), the "
                        + "starting entity, every filter (including dates) and the breakdown, "
                        + "and list assumptions you made. Then build widgets that match it "
                        + "exactly.");
    }

    @Test
    void systemTextCarriesTheSpokenQuestionRules() {
        String system = prompt.systemText();

        assertThat(system)
                .contains("Questions may be spoken: ignore filler words and politeness. "
                        + "Turn relative dates (this year, last quarter, past 90 days, since "
                        + "January, year to date) into exact date filters using today's date. "
                        + "When one question asks for several things, make one widget per "
                        + "thing. Use 1 to 4 widgets unless the user asks for more; do not "
                        + "add tables the user did not ask for. Start from the table that "
                        + "holds the measure (for amounts per customer, start from the "
                        + "invoices or orders table and filter or group through the customer "
                        + "link).");
    }

    @Test
    void followUpRequiresAnUpdatedInterpretation() {
        String system = prompt.followUpSystemText("{\"title\":\"Old\",\"widgets\":[]}");

        assertThat(system)
                .contains("This is a follow-up. Return the complete updated spec: keep "
                        + "widgets the user did not ask to change, with the same ids. Update "
                        + "the interpretation with the spec, restating what the whole updated "
                        + "dashboard answers.");
    }

    @Test
    void noPreviousSpecKeepsThePlainNewQuestionMessages() {
        List<LlmChatClient.Message> messages = prompt.messages("revenue by month", null);

        assertThat(messages.get(0).content()).isEqualTo(prompt.systemText());
        assertThat(messages.get(0).content()).doesNotContain("This is a follow-up");
    }

    private static void seed() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(URL);
        dataSource.setUser("sa");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table departments (id bigint primary key, "
                    + "name varchar(40))");
            statement.execute("create table invoices (id bigint primary key, "
                    + "department_id bigint references departments(id), "
                    + "status varchar(20), amount numeric(10,2), created_at date)");
        }
    }
}
