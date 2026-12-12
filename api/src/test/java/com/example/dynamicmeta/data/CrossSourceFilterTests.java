package com.example.dynamicmeta.data;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.DatabaseType;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RF-004: a related filter whose link crosses into another database runs as
 * a key lookup — the target table is queried for the keys of its matching
 * rows through its own connection and builder, and the base aggregate then
 * narrows to those keys with an internal IN filter. Two in-memory H2
 * databases stand in for the two sources: billing's invoices link to crm's
 * customers across the boundary, while the declared invoices.order_id
 * foreign key stays inside billing, so one query can carry cross-source
 * filters, same-source related filters, same-source related groups and a
 * two-step cross-source group at once.
 */
class CrossSourceFilterTests {

    private static final String BILLING_URL = "jdbc:h2:mem:ste_xsf_billing;DB_CLOSE_DELAY=-1";
    private static final String CRM_URL = "jdbc:h2:mem:ste_xsf_crm;DB_CLOSE_DELAY=-1";
    /** The cross-source proposals the test confirms before asking. */
    private static final String CUSTOMER_LINK =
            "billing:invoices.customer_id->crm:customers.id";
    private static final String ORDER_CUSTOMER_LINK =
            "billing:orders.customer_id->crm:customers.id";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    /** A base entity for the pure builder tests; mirrors the billing invoices table. */
    private static final EntityModel INVOICES = new EntityModel("invoices", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("customer_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("amount", "numeric(10,2)", ColumnCategory.NUMBER, true)),
            List.of("id"));

    @TempDir
    Path tempDir;

    private SourceRegistry registry;
    private DataQueryService service;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties billing = new SourceProperties();
        billing.setUrl(BILLING_URL);
        billing.setUsername("sa");
        billing.setPassword("");
        billing.setSchema("PUBLIC");
        SourceProperties crm = new SourceProperties();
        crm.setUrl(CRM_URL);
        crm.setUsername("sa");
        crm.setPassword("");
        crm.setSchema("PUBLIC");

        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setSources(Map.of("billing", billing, "crm", crm));
        properties.setDefaultPageSize(20);
        properties.setMaxPageSize(100);
        properties.setQueryTimeout(Duration.ofSeconds(15));
        properties.setGraphEnabled(true);

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        SchemaCache cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
        // A cross-source link can only be a proposal, so the overlay confirms
        // the name-matched customer link before any request runs.
        OverlayStore overlay = new OverlayStore(tempDir.resolve("overlay.json"));
        overlay.decide(CUSTOMER_LINK, "confirmed");
        overlay.decide(ORDER_CUSTOMER_LINK, "confirmed");
        RelationshipExpander expander = new RelationshipExpander(
                new SchemaGraphBuilder(registry, cache), overlay);
        service = new DataQueryService(registry, cache,
                new QueryParameterParser(properties), properties, () -> expander,
                () -> new RelatedGroupResolver(expander, cache));
    }

    @AfterEach
    void tearDown() {
        if (registry != null) {
            registry.destroy();
        }
    }

    @Test
    void crossSourceFilterSumsOnlyRowsWithMatchingTargetKeys() throws Exception {
        // customers 2 and 3 are west, so the lookup returns keys {2, 3} and
        // the base query keeps their invoices. Hand calculation:
        //   20.00 + 30.00 (invoices 2 and 3, customer 2)
        //   + 5.00 (invoice 4, customer 3) = 55.00
        // The east row (10.00), the missing customer 9 and the null key drop.
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("metric", "sum:amount", "eq.customer_id->region", "west"));

        assertThat(result.groups()).isEmpty();
        assertThat(result.metrics()).containsExactly("sum_amount");
        assertThat(result.rows()).singleElement().satisfies(row ->
                assertThat(decimal(row.get("sum_amount"))).isEqualByComparingTo("55.00"));
    }

    @Test
    void crossSourceFilterCombinesWithSameSourceFilterAndNormalFilters() throws Exception {
        // One query, every filter kind: the west keys {2, 3} arrive through
        // the cross-database lookup and bind as an IN on customer_id, the
        // cancelled-order exclusion runs as a joined condition on the
        // same-source orders link, and gte.amount is a plain base filter.
        // Hand calculation: invoice 2 (customer 2, order 1 paid, 20.00)
        // passes; invoice 3 (customer 2, order 2 cancelled) drops; invoice 4
        // (customer 3, no order, the neq keeps join misses) drops on amount.
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "customer_id", "metric", "count,sum:amount",
                        "eq.customer_id->region", "west",
                        "neq.order_id->status", "cancelled",
                        "gte.amount", "10"));

        assertThat(result.metrics()).containsExactly("count", "sum_amount");
        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(value(row, "CUSTOMER_ID")).isEqualTo(2L);
            assertThat(value(row, "count")).isEqualTo(1L);
            assertThat(decimal(value(row, "sum_amount"))).isEqualByComparingTo("20.00");
        });
    }

    @Test
    void severalFiltersOnOneLinkNarrowTheLookupTogether() throws Exception {
        // Both conditions on the customers link run ANDed inside the single
        // target lookup: west customers signed on or after 2026-01-17 leave
        // only customer 3, whose invoice is the 5.00 one.
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("metric", "sum:amount",
                        "eq.customer_id->region", "west",
                        "gte.customer_id->signed_on", "2026-01-17"));

        assertThat(result.rows()).singleElement().satisfies(row ->
                assertThat(decimal(value(row, "sum_amount"))).isEqualByComparingTo("5.00"));
    }

    @Test
    void crossSourceFilterCombinesWithCrossSourceGroup() throws Exception {
        // The two-step read applies the IN filter to its step-1 base query,
        // so only the west keys survive before the regions are merged back
        // from crm: invoices 2, 3 and 4 -> count 3, sum 55.00, and the east
        // and null groups never appear.
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "customer_id->region", "metric", "count,sum:amount",
                        "eq.customer_id->region", "west"));

        assertThat(result.groups()).containsExactly("CUSTOMER_ID_region");
        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(value(row, "CUSTOMER_ID_region")).isEqualTo("west");
            assertThat(value(row, "count")).isEqualTo(3L);
            assertThat(decimal(value(row, "sum_amount"))).isEqualByComparingTo("55.00");
        });
    }

    @Test
    void sameSourceFilterRunsInsideTheCrossSourceGroupStepOneQuery() throws Exception {
        // RG-004 step 1 also carries the joined conditions: the regions merge
        // from crm while the cancelled order's invoice drops in the base SQL.
        // Hand calculation (invoice 3, on cancelled order 2, never arrives;
        // the null-order invoice 4 survives the neq's join-miss rule):
        //   west  = invoices 2 + 4           -> count 2, sum 25.00
        //   null  = invoice 5 (missing customer 9) + invoice 6 (null key)
        //                                      -> count 2, sum 11.00
        //   east  = invoice 1                -> count 1, sum 10.00
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "customer_id->region", "metric", "count,sum:amount",
                        "sort", "-sum_amount",
                        "neq.order_id->status", "cancelled"));

        assertThat(result.rows()).map(row -> value(row, "CUSTOMER_ID_region"))
                .containsExactly("west", null, "east");
        assertThat(decimal(value(result.rows().get(0), "sum_amount")))
                .isEqualByComparingTo("25.00");
        assertThat(result.rows().get(1).get("count")).isEqualTo(2L);
        assertThat(decimal(value(result.rows().get(2), "sum_amount")))
                .isEqualByComparingTo("10.00");
    }

    @Test
    void matchingNoKeysAnswersEmptyWithoutQueryingTheBaseTable() throws Exception {
        // No customer is south, so the IN would match nothing: the aggregate
        // reports its shape (groups and metric aliases) and zero rows, and
        // the base query never runs.
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "customer_id", "metric", "count,sum:amount",
                        "eq.customer_id->region", "south"));

        assertThat(result.groups()).containsExactly("CUSTOMER_ID");
        assertThat(result.metrics()).containsExactly("count", "sum_amount");
        assertThat(result.rows()).isEmpty();
    }

    @Test
    void matchingNoKeysAnswersEmptyThroughTheCrossSourceGroupPath() throws Exception {
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "customer_id->region", "metric", "count",
                        "eq.customer_id->region", "south"));

        assertThat(result.groups()).containsExactly("CUSTOMER_ID_region");
        assertThat(result.metrics()).containsExactly("count");
        assertThat(result.rows()).isEmpty();
    }

    @Test
    void crossSourceChainFilterMapsTerminalKeysBackToBase() throws Exception {
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("metric", "sum:amount",
                        "eq.order_id->customer_id->region", "west"));

        // Orders 1, 2 and 3 belong to west customers; their invoice total is
        // 10.00 + 20.00 + 30.00 + 7.00 + 4.00 = 71.00.
        assertThat(result.rows()).singleElement().satisfies(row ->
                assertThat(decimal(value(row, "sum_amount"))).isEqualByComparingTo("71.00"));
    }

    @Test
    void chainFilterWithNoTerminalMatchesAnswersEmpty() throws Exception {
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "order_id->customer_id->region", "metric", "count",
                        "eq.order_id->customer_id->region", "south"));

        assertThat(result.groups()).containsExactly("ORDER_ID_customer_id_region");
        assertThat(result.metrics()).containsExactly("count");
        assertThat(result.rows()).isEmpty();
    }

    @Test
    void chainFilterCombinesWithCrossSourceChainGroup() throws Exception {
        DataQueryService.AggregateResult result = service.aggregate("billing", "invoices",
                parameters("group", "order_id->customer_id->region", "metric", "count",
                        "eq.order_id->customer_id->region", "west"));

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(value(row, "ORDER_ID_customer_id_region")).isEqualTo("west");
            assertThat(value(row, "count")).isEqualTo(5L);
        });
    }

    @Test
    void moreMatchingKeysThanTheCapIsRefused() throws Exception {
        // Four north customers over a cap of three: the lookup reports the
        // target table and tells the caller to narrow the filter, and no
        // base query runs.
        service.crossSourceFilterKeyLimit = 3;

        assertThatThrownBy(() -> service.aggregate("billing", "invoices",
                parameters("metric", "count", "eq.customer_id->region", "north")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("too many matching rows in crm:CUSTOMERS to filter "
                        + "across databases; narrow the filter");
    }

    @Test
    void internalInFilterBindsKeysInChunksOfFiveHundredInsideOneCondition() {
        List<Object> keys = new ArrayList<>();
        for (long id = 1; id <= 600; id++) {
            keys.add(id);
        }
        AggregateSpec spec = specWithKeys(keys);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(INVOICES, spec);

        String sql = statement.sql();
        assertThat(sql).contains("WHERE (\"customer_id\" IN (");
        assertThat(sql).contains(") OR \"customer_id\" IN (");
        assertThat(sql).contains("))");
        assertThat(countOccurrences(sql, " IN (")).isEqualTo(2);
        assertThat(countOccurrences(sql, "?")).isEqualTo(600);
        assertThat(statement.parameters()).hasSize(600);
    }

    @Test
    void aSingleChunkStaysAnUnparenthesisedIn() {
        AggregateSpec spec = specWithKeys(List.of(1L, 2L, 3L));

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(INVOICES, spec);

        assertThat(statement.sql()).isEqualTo(
                "SELECT \"customer_id\", COUNT(*) AS \"count\""
                        + " FROM \"invoices\""
                        + " WHERE \"customer_id\" IN (?, ?, ?)"
                        + " GROUP BY \"customer_id\" ORDER BY \"count\" DESC");
        assertThat(statement.parameters()).containsExactly(1L, 2L, 3L);
    }

    @Test
    void inFilterIsNeverAcceptedFromRequestParameters() {
        AggregateParameterParser parser =
                new AggregateParameterParser(new QueryParameterParser(20, 200));
        // The row-query vocabulary has no in. operator and the related-filter
        // operator set has no in, so neither spelling of an IN reaches a spec;
        // even a resolved related filter parses with internalInFilters empty.
        assertThatThrownBy(() -> parser.parse(INVOICES, parameters("in.customer_id", "1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                parser.parse(INVOICES, parameters("in.customer_id->region", "west")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown filter operator 'in'");
        assertThat(parser.parse(INVOICES,
                parameters("metric", "count", "eq.customer_id->region", "west"))
                .internalInFilters()).isEmpty();
    }

    private static AggregateSpec specWithKeys(List<Object> keys) {
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("customer_id", (DateBucket) null)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);
        return spec.withInternalInFilters(
                List.of(new AggregateSpec.InFilter("customer_id", keys)));
    }

    private static Map<String, List<String>> parameters(String... keysAndValues) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            parameters.put(keysAndValues[i], List.of(keysAndValues[i + 1]));
        }
        return parameters;
    }

    /** Reads a row value ignoring the key's case, like the service's own helpers. */
    private static Object value(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static BigDecimal decimal(Object value) {
        assertThat(value).isNotNull();
        return new BigDecimal(value.toString());
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
            count++;
        }
        return count;
    }

    /**
     * billing holds the invoices and the same-source orders they reference by
     * a declared foreign key; crm holds the customers the invoices link to
     * across databases (the name-matched proposal confirmed in setUp). Four
     * north customers exist so a lowered key cap can trip on them alone.
     */
    private static void seed() throws Exception {
        JdbcDataSource billingSource = new JdbcDataSource();
        billingSource.setURL(BILLING_URL);
        billingSource.setUser("sa");
        try (Connection connection = billingSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table orders (id bigint primary key, status varchar(20),"
                    + " order_date date, customer_id bigint)");
            statement.execute("insert into orders values "
                    + "(1, 'paid', date '2025-03-10', 2),"
                    + " (2, 'cancelled', date '2025-05-01', 2),"
                    + " (3, 'paid', date '2025-09-20', 3)");
            statement.execute("create table invoices (id bigint primary key, customer_id bigint,"
                    + " order_id bigint references orders(id), amount numeric(10,2))");
            statement.execute("insert into invoices values "
                    + "(1, 1, 1, 10.00), (2, 2, 1, 20.00), (3, 2, 2, 30.00),"
                    + " (4, 3, null, 5.00), (5, 9, 1, 7.00), (6, null, 3, 4.00)");
        }
        JdbcDataSource crmSource = new JdbcDataSource();
        crmSource.setURL(CRM_URL);
        crmSource.setUser("sa");
        try (Connection connection = crmSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table customers (id bigint primary key,"
                    + " region varchar(20), signed_on date)");
            statement.execute("insert into customers values "
                    + "(1, 'east', date '2025-12-20'), (2, 'west', date '2026-01-15'),"
                    + " (3, 'west', date '2026-01-20'), (4, 'north', null),"
                    + " (5, 'north', null), (6, 'north', null), (7, 'north', null)");
        }
    }
}
