package com.example.dynamicmeta.llm;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.data.DataSourceDefinitions;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.graph.GraphIds;
import com.example.dynamicmeta.graph.GraphRelationship;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SchemaSummaryTests {

    private static final String CRM_URL = "jdbc:h2:mem:ste_llm_crm;DB_CLOSE_DELAY=-1";
    private static final String COMMERCE_URL = "jdbc:h2:mem:ste_llm_commerce;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final JdbcConnectionFactory FACTORY =
            new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60));
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    @TempDir
    Path tempDir;

    private SourceRegistry registry;
    private OverlayStore overlay;
    private SchemaSummary summary;
    private SchemaCache cache;
    private SchemaGraphBuilder graphBuilder;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setSources(Map.of(
                "crm", source(CRM_URL, List.of("customers.secret_note")),
                "commerce", source(COMMERCE_URL, List.of())));
        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                FACTORY, PARSER, Duration.ofSeconds(10));
        SchemaDiscoveryService discovery = new SchemaDiscoveryService(null, properties,
                POLICY, FACTORY);
        cache = new SchemaCache(registry, discovery, properties);
        graphBuilder = new SchemaGraphBuilder(registry, cache);
        overlay = new OverlayStore(tempDir.resolve("overlay.json"));
        summary = new SchemaSummary(graphBuilder, overlay, cache, registry, properties);
        mvc = MockMvcBuilders.standaloneSetup(new LlmController(summary)).build();
    }

    @AfterEach
    void close() {
        if (registry != null) registry.destroy();
    }

    @Test
    void listsEntitiesColumnsAndOnlyDeclaredOrConfirmedLinks() {
        String proposal = GraphIds.relationshipId("commerce:orders.customer_id", "crm:customers.id");
        overlay.decide(proposal, "confirmed");
        overlay.setLabel("crm:customers", "Customers", "CRM accounts");

        String text = summary.text(summary.summarize(null, false));

        assertThat(text).contains("commerce:orders (table, key ID)")
                .contains("crm:customers (table, key ID) - Customers: CRM accounts")
                .contains("columns: ID NUMBER")
                .contains("id <- commerce:orders.customer_id")
                // RG-005: the usable (outgoing) link names its target entity and
                // its first columns; crm:customers has seven visible ones.
                .contains("customer_id -> crm:customers (id, name, phone, street, town, website, ...)")
                .doesNotContain("SECRET_NOTE");
    }

    @Test
    void proposedRelationshipAndHiddenColumnDoNotAppear() {
        String proposal = GraphIds.relationshipId("commerce:orders.customer_id", "crm:customers.id");
        assertThat(graphBuilder.build(null).relationships())
                .anySatisfy(relationship -> {
                    assertThat(relationship.id()).isEqualTo(proposal);
                    assertThat(relationship.status()).isEqualTo(GraphRelationship.PROPOSED);
                });

        String text = summary.text(summary.summarize(null, false));

        assertThat(text).contains("crm:customers", "commerce:orders")
                .doesNotContain("commerce:orders.customer_id")
                .doesNotContain("SECRET_NOTE");
    }

    @Test
    void dashboardTextListsProposedLinksButDefaultSummaryDoesNot() {
        String text = summary.dashboardText(null, false);

        assertThat(text)
                .contains("proposed links (need confirmation): customer_id -> crm:customers")
                .doesNotContain("values:");
        assertThat(summary.text(summary.summarize(null, false)))
                .doesNotContain("proposed links (need confirmation)");
    }

    @Test
    void dashboardTextOmitsRejectedLinks() {
        String proposal = GraphIds.relationshipId("commerce:orders.customer_id", "crm:customers.id");
        overlay.decide(proposal, "rejected");

        assertThat(summary.dashboardText(null, false))
                .doesNotContain("proposed links (need confirmation)");
    }

    @Test
    void textForTwoSourceSchemaStaysUnder32Kb() throws Exception {
        byte[] response = mvc.perform(get("/api/llm/schema"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        assertThat(response.length).isLessThan(32 * 1024);
    }

    @Test
    void sourceFilterReturnsOnlyThatSourceAndUnknownSourceIsNotFound() throws Exception {
        mvc.perform(get("/api/llm/schema").param("sources", "crm"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("crm:customers")
                        .doesNotContain("commerce:orders"));

        mvc.perform(get("/api/llm/schema").param("sources", "unknown"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void jsonAndTextFormatsContainTheSameEntities() throws Exception {
        String text = mvc.perform(get("/api/llm/schema"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String json = mvc.perform(get("/api/llm/schema").param("format", "json"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode entities = new ObjectMapper().readTree(json).path("entities");
        assertThat(entities).extracting(entity -> entity.path("id").asText())
                .containsExactly("commerce:orders", "crm:customers");
        assertThat(entities).allSatisfy(entity ->
                assertThat(text).contains(entity.path("id").asText() + " ("));
        assertThat(text.lines().filter(line -> line.matches("^[^\\s]+:[^\\s]+ \\(.*")))
                .hasSameSizeAs(entities);
    }

    @Test
    void valuesListsOnlyLowCardinalityTextValues() throws Exception {
        mvc.perform(get("/api/llm/schema").param("values", "true"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("STATUS TEXT [values: NEW | PAID]")
                        .doesNotContain("values: customer-"));

        mvc.perform(get("/api/llm/schema").param("format", "json").param("values", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entities[0].id").value("commerce:orders"))
                .andExpect(jsonPath("$.entities[0].columns[3].values.length()").value(2));
    }

    @Test
    void failedColumnLookupIsEmptyAndEveryEntityStillAppears() throws Exception {
        // Prime the schema, then make just the cached STATUS column impossible to query.
        cache.get("commerce");
        try (Connection connection = dataSource(COMMERCE_URL).getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("alter table orders drop column status");
        }

        mvc.perform(get("/api/llm/schema").param("format", "json").param("values", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entities.length()").value(2))
                .andExpect(jsonPath("$.entities[0].id").value("commerce:orders"))
                .andExpect(jsonPath("$.entities[0].columns[3].values.length()").value(0))
                .andExpect(jsonPath("$.entities[1].id").value("crm:customers"));
    }

    @Test
    void clobTextColumnHasNoValues() throws Exception {
        mvc.perform(get("/api/llm/schema").param("format", "json").param("values", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entities[0].columns[2].name").value("NOTES"))
                .andExpect(jsonPath("$.entities[0].columns[2].values.length()").value(0));

        assertThat(SchemaSummary.isLargeObjectText("CLOB CHARACTER LARGE OBJECT"))
                .isTrue();
    }

    @Test
    void refreshedSchemaDropsCachedValues() throws Exception {
        assertThat(summary.text(summary.summarize(null, true)))
                .contains("STATUS TEXT [values: NEW | PAID]")
                .doesNotContain("SHIPPED");
        try (Connection connection = dataSource(COMMERCE_URL).getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("insert into orders values (4, 4, 'SHIPPED', 'later')");
        }

        assertThat(summary.text(summary.summarize(null, true))).doesNotContain("SHIPPED");
        cache.refresh("commerce");

        assertThat(summary.text(summary.summarize(null, true)))
                .contains("STATUS TEXT [values: NEW | PAID | SHIPPED]");
    }

    private static SourceProperties source(String url, List<String> hidden) {
        SourceProperties source = new SourceProperties();
        source.setUrl(url);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");
        source.setHiddenColumns(hidden);
        return source;
    }

    private static void seed() throws Exception {
        JdbcDataSource crm = dataSource(CRM_URL);
        try (Connection connection = crm.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            // Seven visible columns (secret_note stays hidden), named so they
            // sort after id and name: the link line must name at most six.
            statement.execute("create table customers (id bigint primary key, name varchar(80), "
                    + "secret_note varchar(80), phone varchar(30), street varchar(60), "
                    + "town varchar(40), website varchar(80), zip varchar(12))");
            try (PreparedStatement insert = connection.prepareStatement(
                    "insert into customers (id, name, secret_note) values (?, ?, ?)") ) {
                for (int i = 1; i <= 21; i++) {
                    insert.setLong(1, i);
                    insert.setString(2, "customer-" + i);
                    insert.setString(3, "hidden-" + i);
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        }
        JdbcDataSource commerce = dataSource(COMMERCE_URL);
        try (Connection connection = commerce.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table orders (id bigint primary key, customer_id bigint, "
                    + "status varchar(20), notes clob)");
            statement.execute("insert into orders values "
                    + "(1, 1, 'NEW', 'one'), (2, 2, 'PAID', 'two'), (3, 3, 'NEW', 'three')");
        }
    }

    private static JdbcDataSource dataSource(String url) {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL(url);
        source.setUser("sa");
        source.setPassword("");
        return source;
    }
}
