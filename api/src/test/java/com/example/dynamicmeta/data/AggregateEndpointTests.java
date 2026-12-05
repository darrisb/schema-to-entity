package com.example.dynamicmeta.data;

import com.example.dynamicmeta.SchemaDiscoveryService;
import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.SchemaToEntityProperties.SourceProperties;
import com.example.dynamicmeta.connection.ConnectionPolicy;
import com.example.dynamicmeta.connection.ConnectionStringParser;
import com.example.dynamicmeta.connection.JdbcConnectionFactory;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AggregateEndpointTests {

    private static final String URL = "jdbc:h2:mem:ste_aggregate;DB_CLOSE_DELAY=-1";
    /** RG-004: the second database, holding the customers the invoices link to. */
    private static final String CRM_URL = "jdbc:h2:mem:ste_aggregate_crm;DB_CLOSE_DELAY=-1";
    /** The cross-source proposal the test confirms before asking. */
    private static final String CUSTOMER_LINK =
            "orders:invoices.customer_id->crm:customers.id";
    private static final String BULK_CUSTOMER_LINK =
            "orders:bulk_invoices.customer_id->crm:customers.id";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);
    @TempDir
    Path tempDir;
    private SourceRegistry registry;
    private OverlayStore overlay;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");
        source.setHiddenColumns(List.of("secret"));
        SourceProperties crm = new SourceProperties();
        crm.setUrl(CRM_URL);
        crm.setUsername("sa");
        crm.setPassword("");
        crm.setSchema("PUBLIC");

        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setSources(Map.of("orders", source, "crm", crm));
        properties.setDefaultPageSize(20);
        properties.setMaxPageSize(100);
        properties.setQueryTimeout(Duration.ofSeconds(15));
        // RG-003: a same-source related group resolves through the graph, so
        // the expander and resolver are wired as the starter wires them.
        properties.setGraphEnabled(true);

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        SchemaCache cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
        // RG-004: a cross-source link can only be a proposal, so the overlay
        // confirms the name-matched customer links before any request runs.
        overlay = new OverlayStore(tempDir.resolve("overlay.json"));
        overlay.decide(CUSTOMER_LINK, "confirmed");
        overlay.decide(BULK_CUSTOMER_LINK, "confirmed");
        RelationshipExpander expander = new RelationshipExpander(
                new SchemaGraphBuilder(registry, cache), overlay);
        DataQueryService service = new DataQueryService(registry, cache,
                new QueryParameterParser(properties), properties, () -> expander,
                () -> new RelatedGroupResolver(expander, cache));
        mockMvc = MockMvcBuilders.standaloneSetup(new DataController(service)).build();
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    @Test
    void countsByStatusAndSumsTotalsWithFilter() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("group", "status")
                        .param("metric", "count,sum:total")
                        .param("eq.region", "east")
                        .param("sort", "status"))
                .andExpect(status().isOk())
                .andExpect(header().string(DataController.SCHEMA_VERSION_HEADER,
                        matchesPattern("[0-9a-f]{12}")))
                .andExpect(jsonPath("$.groups[0]").value("STATUS"))
                .andExpect(jsonPath("$.metrics[0]").value("count"))
                .andExpect(jsonPath("$.metrics[1]").value("sum_total"))
                .andExpect(jsonPath("$.rows[0].STATUS").value("closed"))
                .andExpect(jsonPath("$.rows[0].count").value(1))
                .andExpect(jsonPath("$.rows[0].sum_total").value(5.5))
                .andExpect(jsonPath("$.rows[1].STATUS").value("open"))
                .andExpect(jsonPath("$.rows[1].count").value(2))
                .andExpect(jsonPath("$.rows[1].sum_total").value(30.5));
    }

    @Test
    void sumOnlyWithoutSortReturns200() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("group", "status")
                        .param("metric", "sum:total"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics[0]").value("sum_total"))
                .andExpect(jsonPath("$.rows[0].sum_total").value(129.5))
                .andExpect(jsonPath("$.rows[1].sum_total").value(5.5));
    }

    @Test
    void countColumnWithoutSortReturns200() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("group", "status")
                        .param("metric", "count:region"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics[0]").value("count_region"))
                .andExpect(jsonPath("$.rows[0].count_region").value(3));
    }

    @Test
    void badMetricSyntaxReturns400Error() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("group", "status").param("metric", "sum"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void hiddenGroupColumnReturns400() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("group", "secret").param("metric", "count"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void hiddenMetricColumnReturns400() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("metric", "max:secret"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void hiddenFilterColumnReturns400() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("metric", "count")
                        .param("eq.secret", "a"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void metricAliasesEqualRowKeysWhenRequestUsesDifferentColumnCasing() throws Exception {
        mockMvc.perform(get("/api/data/orders/sales/aggregate")
                        .param("metric", "SuM:ToTaL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metrics[0]").value("sum_total"))
                .andExpect(jsonPath("$.metrics.length()").value(1))
                .andExpect(jsonPath("$.rows[0].length()").value(1))
                .andExpect(jsonPath("$.rows[0].sum_total").value(135.0));
    }

    @Test
    void monthBucketGroupsRowsIntoIsoMonthsInTimeOrder() throws Exception {
        mockMvc.perform(get("/api/data/orders/payments/aggregate")
                        .param("group", "paid_on:month")
                        .param("metric", "count,sum:amount")
                        .param("gte.paid_on", "2026-01-01")
                        .param("lt.paid_on", "2026-04-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("PAID_ON_month"))
                .andExpect(jsonPath("$.metrics[0]").value("count"))
                .andExpect(jsonPath("$.metrics[1]").value("sum_amount"))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].PAID_ON_month").value("2026-01-01"))
                .andExpect(jsonPath("$.rows[0].count").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(15.5))
                .andExpect(jsonPath("$.rows[1].PAID_ON_month").value("2026-02-01"))
                .andExpect(jsonPath("$.rows[1].count").value(1))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(20.0))
                .andExpect(jsonPath("$.rows[2].PAID_ON_month").value("2026-03-01"))
                .andExpect(jsonPath("$.rows[2].count").value(1))
                .andExpect(jsonPath("$.rows[2].sum_amount").value(7.25));
    }

    @Test
    void yearBucketGroupsRowsAcrossYears() throws Exception {
        mockMvc.perform(get("/api/data/orders/payments/aggregate")
                        .param("group", "paid_on:year")
                        .param("metric", "count,sum:amount"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("PAID_ON_year"))
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[0].PAID_ON_year").value("2025-01-01"))
                .andExpect(jsonPath("$.rows[0].count").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(150.0))
                .andExpect(jsonPath("$.rows[1].PAID_ON_year").value("2026-01-01"))
                .andExpect(jsonPath("$.rows[1].count").value(4))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(42.75));
    }

    @Test
    void monthBucketCombinesWithPlainStatusGroup() throws Exception {
        mockMvc.perform(get("/api/data/orders/payments/aggregate")
                        .param("group", "status,paid_on:month")
                        .param("metric", "count,sum:amount")
                        .param("gte.paid_on", "2026-01-01")
                        .param("lt.paid_on", "2026-04-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups.length()").value(2))
                .andExpect(jsonPath("$.groups[0]").value("STATUS"))
                .andExpect(jsonPath("$.groups[1]").value("PAID_ON_month"))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].STATUS").value("open"))
                .andExpect(jsonPath("$.rows[0].PAID_ON_month").value("2026-01-01"))
                .andExpect(jsonPath("$.rows[0].count").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(15.5))
                .andExpect(jsonPath("$.rows[1].STATUS").value("closed"))
                .andExpect(jsonPath("$.rows[1].PAID_ON_month").value("2026-02-01"))
                .andExpect(jsonPath("$.rows[1].count").value(1))
                .andExpect(jsonPath("$.rows[2].STATUS").value("refunded"))
                .andExpect(jsonPath("$.rows[2].PAID_ON_month").value("2026-03-01"))
                .andExpect(jsonPath("$.rows[2].sum_amount").value(7.25));
    }

    @Test
    void sameSourceRelatedGroupRunsAsOneJoinAndReportsJoinedNames() throws Exception {
        mockMvc.perform(get("/api/data/orders/expenses/aggregate")
                        .param("group", "department_id->name")
                        .param("metric", "count,sum:amount")
                        .param("sort", "department_id_name"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("DEPARTMENT_ID_name"))
                .andExpect(jsonPath("$.metrics[0]").value("count"))
                .andExpect(jsonPath("$.metrics[1]").value("sum_amount"))
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[0].DEPARTMENT_ID_name").value("office"))
                .andExpect(jsonPath("$.rows[0].count").value(1))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(20.0))
                .andExpect(jsonPath("$.rows[1].DEPARTMENT_ID_name").value("tools"))
                .andExpect(jsonPath("$.rows[1].count").value(2))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(25.5));
    }

    @Test
    void sameSourceRelatedFiltersRunInsideTheGroupedJoin() throws Exception {
        // RF-003: order_items joins orders once — the link column is both
        // grouped and filtered — and the joined conditions exclude cancelled
        // order 2 (item 3) and pre-2025 order 4 (item 5). Orphan item 7 also
        // survives the NULL-retaining neq, but its NULL order_date fails the
        // date range. Hand calculation:
        //   2025-03 = order 1, items 1+2 (10.00 + 4.50) -> 14.50
        //   2025-06 = order 5 refunded (kept, only cancelled drops) -> 12.00
        //   2025-09 = order 3, item 4 -> 20.00
        mockMvc.perform(get("/api/data/orders/order_items/aggregate")
                        .param("group", "order_id->order_date:month")
                        .param("metric", "sum:line_total")
                        .param("neq.order_id->status", "cancelled")
                        .param("gte.order_id->order_date", "2025-01-01")
                        .param("lt.order_id->order_date", "2026-01-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("ORDER_ID_order_date_month"))
                .andExpect(jsonPath("$.metrics[0]").value("sum_line_total"))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].ORDER_ID_order_date_month").value("2025-03-01"))
                .andExpect(jsonPath("$.rows[0].sum_line_total").value(14.5))
                .andExpect(jsonPath("$.rows[1].ORDER_ID_order_date_month").value("2025-06-01"))
                .andExpect(jsonPath("$.rows[1].sum_line_total").value(12.0))
                .andExpect(jsonPath("$.rows[2].ORDER_ID_order_date_month").value("2025-09-01"))
                .andExpect(jsonPath("$.rows[2].sum_line_total").value(20.0));
    }

    @Test
    void relatedNeqFilterKeepsOrphanRowThroughTheEndpoint() throws Exception {
        // Review fix: item 7 has a NULL order_id, so the LEFT JOIN misses and
        // j1.status is NULL — "not cancelled" still holds for it, and a plain
        // `<> ?` would have silently dropped the row. Only the neq is applied,
        // so the join miss survives into a NULL month bucket (row position
        // depends on the dialect's NULL ordering, hence the filters).
        mockMvc.perform(get("/api/data/orders/order_items/aggregate")
                        .param("group", "order_id->order_date:month")
                        .param("metric", "sum:line_total")
                        .param("neq.order_id->status", "cancelled"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(5))
                .andExpect(jsonPath(
                        "$.rows[?(@.ORDER_ID_order_date_month == null)].sum_line_total")
                        .value(3.0))
                .andExpect(jsonPath(
                        "$.rows[?(@.ORDER_ID_order_date_month == '2025-05-01')]")
                        .isEmpty())
                .andExpect(jsonPath(
                        "$.rows[?(@.ORDER_ID_order_date_month == '2025-03-01')].sum_line_total")
                        .value(14.5));
    }

    @Test
    void sameSourceRelatedFilterWithoutAGroupedLinkColumnJoinsOnce() throws Exception {
        // expenses.declared FK to departments: filter by the department name
        // only. Hand calculation: office is department 2, whose only expense
        // is item 3 (20.00); tools (items 1+2) is excluded.
        mockMvc.perform(get("/api/data/orders/expenses/aggregate")
                        .param("group", "department_id")
                        .param("metric", "sum:amount")
                        .param("eq.department_id->name", "office"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("DEPARTMENT_ID"))
                .andExpect(jsonPath("$.metrics[0]").value("sum_amount"))
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.rows[0].DEPARTMENT_ID").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(20.0));
    }

    @Test
    void crossSourceRelatedFilterLooksMatchingKeysUpInTheOtherDatabase() throws Exception {
        // RF-004: customers lives in the crm database, so the filter first
        // reads the west keys {2, 3} there, then narrows the base invoice
        // query with an IN on customer_id. Hand calculation: invoices 3 and
        // 4 -> count 1 each, sums 30.00 and 5.00; the east customer's rows,
        // the missing customer 9 and the null key all drop out.
        mockMvc.perform(get("/api/data/orders/invoices/aggregate")
                        .param("group", "customer_id")
                        .param("metric", "count,sum:amount")
                        .param("eq.customer_id->region", "west")
                        .param("sort", "customer_id"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("CUSTOMER_ID"))
                .andExpect(jsonPath("$.metrics[0]").value("count"))
                .andExpect(jsonPath("$.metrics[1]").value("sum_amount"))
                .andExpect(jsonPath("$.rows.length()").value(2))
                .andExpect(jsonPath("$.rows[0].CUSTOMER_ID").value(2))
                .andExpect(jsonPath("$.rows[0].count").value(1))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(30.0))
                .andExpect(jsonPath("$.rows[1].CUSTOMER_ID").value(3))
                .andExpect(jsonPath("$.rows[1].count").value(1))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(5.0));
    }

    @Test
    void crossSourceRelatedGroupMergesGroupsFromTheOtherDatabase() throws Exception {
        // RG-004 two-step read: invoices group by their own customer_id, the
        // regions come from customers in the crm database, and keys 1 and 2
        // (east, west) merge by region. Hand calculation:
        //   east  = (10 + 20)              -> count 2, sum 30, min 10, max 20
        //   west  = (30 + 5)               -> count 2, sum 35, min  5, max 30
        //   null  = (7 for the missing customer 9 + 4 for the null key)
        mockMvc.perform(get("/api/data/orders/invoices/aggregate")
                        .param("group", "customer_id->region")
                        .param("metric", "count,sum:amount,min:amount,max:amount")
                        .param("sort", "customer_id_region"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("CUSTOMER_ID_region"))
                .andExpect(jsonPath("$.metrics.length()").value(4))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].CUSTOMER_ID_region").value("east"))
                .andExpect(jsonPath("$.rows[0].CUSTOMER_ID").doesNotExist())
                .andExpect(jsonPath("$.rows[0].count").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(30.0))
                .andExpect(jsonPath("$.rows[0].min_amount").value(10.0))
                .andExpect(jsonPath("$.rows[0].max_amount").value(20.0))
                .andExpect(jsonPath("$.rows[1].CUSTOMER_ID_region").value("west"))
                .andExpect(jsonPath("$.rows[1].count").value(2))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(35.0))
                .andExpect(jsonPath("$.rows[1].min_amount").value(5.0))
                .andExpect(jsonPath("$.rows[1].max_amount").value(30.0))
                .andExpect(jsonPath("$.rows[2].CUSTOMER_ID_region").value(nullValue()))
                .andExpect(jsonPath("$.rows[2].count").value(2))
                .andExpect(jsonPath("$.rows[2].sum_amount").value(11.0));
    }

    @Test
    void crossSourceBucketMergesKeysIntoTheirPeriods() throws Exception {
        // RG-004 with a date bucket: the step-2 lookup truncates each
        // customer's signed_on date to the first day of its month, so
        // customers 2 and 3 (signed in January) merge into one group.
        // Hand calculation:
        //   2025-12-01 = customer 1 (10 + 20)          -> count 2, sum 30
        //   2026-01-01 = customers 2 and 3 (30 + 5)    -> count 2, sum 35
        //   null       = missing customer 9 + null key (7 + 4) -> count 2, sum 11
        mockMvc.perform(get("/api/data/orders/invoices/aggregate")
                        .param("group", "customer_id->signed_on:month")
                        .param("metric", "count,sum:amount"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups[0]").value("CUSTOMER_ID_signed_on_month"))
                .andExpect(jsonPath("$.metrics[0]").value("count"))
                .andExpect(jsonPath("$.metrics[1]").value("sum_amount"))
                .andExpect(jsonPath("$.rows.length()").value(3))
                .andExpect(jsonPath("$.rows[0].CUSTOMER_ID_signed_on_month").value("2025-12-01"))
                .andExpect(jsonPath("$.rows[0].count").value(2))
                .andExpect(jsonPath("$.rows[0].sum_amount").value(30.0))
                .andExpect(jsonPath("$.rows[1].CUSTOMER_ID_signed_on_month").value("2026-01-01"))
                .andExpect(jsonPath("$.rows[1].count").value(2))
                .andExpect(jsonPath("$.rows[1].sum_amount").value(35.0))
                .andExpect(jsonPath("$.rows[2].CUSTOMER_ID_signed_on_month").value(nullValue()))
                .andExpect(jsonPath("$.rows[2].count").value(2))
                .andExpect(jsonPath("$.rows[2].sum_amount").value(11.0));
    }

    @Test
    void crossSourceAvgIsRefusedWithTheCombineHint() throws Exception {
        mockMvc.perform(get("/api/data/orders/invoices/aggregate")
                        .param("group", "customer_id->region")
                        .param("metric", "avg:amount"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value("avg cannot be combined across databases; use sum and count"));
    }

    @Test
    void crossSourceAggregateBeyondTheGroupCapIsRefused() throws Exception {
        // bulk_invoices has 5001 distinct customer keys, over the 5000-group
        // cap, so the request is refused before any lookup crosses databases.
        mockMvc.perform(get("/api/data/orders/bulk_invoices/aggregate")
                        .param("group", "customer_id->region")
                        .param("metric", "count"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error")
                        .value("too many groups to combine across databases; add a filter"));
    }

    private static void seed() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(URL);
        dataSource.setUser("sa");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table sales (id bigint primary key, status varchar(20), "
                    + "region varchar(20), total numeric(10,2), secret varchar(20))");
            statement.execute("insert into sales values "
                    + "(1, 'open', 'east', 10.00, 'a'),"
                    + "(2, 'open', 'east', 20.50, 'b'),"
                    + "(3, 'closed', 'east', 5.50, 'c'),"
                    + "(4, 'open', 'west', 99.00, 'd')");
            statement.execute("create table payments (id bigint primary key, paid_on date, "
                    + "amount numeric(10,2), status varchar(20))");
            statement.execute("insert into payments values "
                    + "(1, date '2025-06-01', 50.00, 'closed'),"
                    + "(2, date '2025-11-15', 100.00, 'closed'),"
                    + "(3, date '2026-01-05', 10.00, 'open'),"
                    + "(4, date '2026-01-22', 5.50, 'open'),"
                    + "(5, date '2026-02-10', 20.00, 'closed'),"
                    + "(6, date '2026-03-03', 7.25, 'refunded')");
            statement.execute("create table departments (id bigint primary key, "
                    + "name varchar(40))");
            statement.execute("insert into departments values (1, 'tools'), (2, 'office')");
            statement.execute("create table expenses (id bigint primary key, department_id bigint "
                    + "references departments(id), amount numeric(10,2))");
            statement.execute("insert into expenses values "
                    + "(1, 1, 10.00), (2, 1, 15.50), (3, 2, 20.00)");
            // RF-003: order_items links to orders by a declared FK, so related
            // filters run inside the grouped join.
            statement.execute("create table orders (id bigint primary key, status varchar(20), "
                    + "order_date date)");
            statement.execute("insert into orders values "
                    + "(1, 'paid', date '2025-03-10'), (2, 'cancelled', date '2025-05-01'),"
                    + " (3, 'paid', date '2025-09-20'), (4, 'paid', date '2024-11-05'),"
                    + " (5, 'refunded', date '2025-06-15')");
            statement.execute("create table order_items (id bigint primary key, order_id bigint "
                    + "references orders(id), line_total numeric(10,2))");
            statement.execute("insert into order_items values "
                    + "(1, 1, 10.00), (2, 1, 4.50), (3, 2, 99.00), (4, 3, 20.00),"
                    + " (5, 4, 7.00), (6, 5, 12.00), (7, null, 3.00)");
            // RG-004: customer_id is a plain number here; the customers table
            // lives in another database, so the link is cross-source.
            statement.execute("create table invoices (id bigint primary key, "
                    + "customer_id bigint, amount numeric(10,2))");
            statement.execute("insert into invoices values "
                    + "(1, 1, 10.00), (2, 1, 20.00), (3, 2, 30.00),"
                    + "(4, 3, 5.00), (5, 9, 7.00), (6, null, 4.00)");
            statement.execute("create table bulk_invoices (id bigint primary key, "
                    + "customer_id bigint, amount numeric(10,2))");
            for (int from = 1; from <= 5001; from += 500) {
                StringBuilder rows = new StringBuilder("insert into bulk_invoices values ");
                for (int id = from; id < from + 500 && id <= 5001; id++) {
                    rows.append(rows.charAt(rows.length() - 1) == ')' ? ", " : "")
                            .append('(').append(id).append(", ").append(id).append(", 1.00)");
                }
                statement.execute(rows.toString());
            }
        }
        JdbcDataSource crmSource = new JdbcDataSource();
        crmSource.setURL(CRM_URL);
        crmSource.setUser("sa");
        try (Connection connection = crmSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table customers (id bigint primary key, "
                    + "region varchar(20), signed_on date)");
            statement.execute("insert into customers values "
                    + "(1, 'east', date '2025-12-20'), (2, 'west', date '2026-01-15'),"
                    + " (3, 'west', date '2026-01-20')");
        }
    }
}
