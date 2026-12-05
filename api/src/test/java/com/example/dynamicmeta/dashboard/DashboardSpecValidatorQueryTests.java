package com.example.dynamicmeta.dashboard;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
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

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Query validation of dashboard specs: every widget is turned into the
 * parameter map the data endpoints receive and run through the real parsers
 * against the same H2 schema the aggregate endpoint tests use (hidden column
 * {@code secret} included), so a valid spec is exactly a query the data API
 * accepts.
 */
class DashboardSpecValidatorQueryTests {

    private static final String URL = "jdbc:h2:mem:ste_dashboard_query;DB_CLOSE_DELAY=-1";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    private SourceRegistry registry;
    private DashboardSpecValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        seed();
        SourceProperties source = new SourceProperties();
        source.setUrl(URL);
        source.setUsername("sa");
        source.setPassword("");
        source.setSchema("PUBLIC");
        source.setHiddenColumns(List.of("secret"));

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
        validator = new DashboardSpecValidator(cache, new QueryParameterParser(properties));
    }

    @AfterEach
    void tearDown() {
        if (registry != null) registry.destroy();
    }

    /** A valid kpi widget: one metric, one matching y name. */
    private static DashboardWidget kpi(String entity, String metric, String y) {
        return new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total", entity,
                List.of(), List.of(metric), Map.of(), List.of(), null, null, null,
                List.of(y), null);
    }

    /** A valid bar-chart widget: one group, one metric, matching x and y. */
    private static DashboardWidget barChart(String entity, String x, String y) {
        return new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By status", entity,
                List.of("status"), List.of("count"), Map.of(), List.of(), null, null,
                x, List.of(y), null);
    }

    /** A valid table widget with the given fields. */
    private static DashboardWidget table(String entity, List<String> fields) {
        return table(entity, fields, "w1");
    }

    /** A valid table widget with the given fields and id. */
    private static DashboardWidget table(String entity, List<String> fields, String id) {
        return new DashboardWidget(id, DashboardWidget.TYPE_TABLE, "Invoices", entity,
                List.of(), List.of(), Map.of(), fields, null, null, null, List.of(), null);
    }

    @Test
    void validAggregateAndTableWidgetsPass() {
        DashboardSpec spec = new DashboardSpec("Revenue overview", List.of(
                new DashboardWidget("w1", DashboardWidget.TYPE_KPI, "Total", "orders:sales",
                        List.of(), List.of("sum:total"), Map.of(), List.of(), null, null,
                        null, List.of("sum_total"), null),
                new DashboardWidget("w2", DashboardWidget.TYPE_BAR_CHART, "By status",
                        "orders:sales", List.of("status"), List.of("count"), Map.of(),
                        List.of(), null, null, "status", List.of("count"), null),
                new DashboardWidget("w3", DashboardWidget.TYPE_LINE_CHART, "By month",
                        "orders:payments", List.of("paid_on:month"), List.of("count,sum:amount"),
                        Map.of("gte.paid_on", "2026-01-01"), List.of(), "paid_on_month", 24,
                        "paid_on_month", List.of("count", "sum_amount"), null),
                table("orders:sales", List.of("id", "status", "total"), "w4")));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void unknownEntityAndUnknownSourceAreReportedWithTheRequestedName() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(kpi("billing:invoicez", "count", "count"))));

        assertThat(result.errors()).containsExactly("w1: unknown entity billing:invoicez");

        result = validator.validate(new DashboardSpec("Revenue",
                List.of(kpi("warehouse:sales", "count", "count"))));

        assertThat(result.errors()).containsExactly("w1: unknown entity warehouse:sales");
    }

    @Test
    void unknownColumnInMetricIsReported() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(kpi("orders:sales", "sum:totalz", "sum_totalz"))));

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("unknown column 'totalz'");
        });
    }

    @Test
    void sumOnTextColumnIsReported() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(kpi("orders:sales", "sum:status", "sum_status"))));

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("sum is not allowed for text column");
        });
    }

    @Test
    void badXNameIsReportedWithTheAllowedGroupNames() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(barChart("orders:sales", "statusz", "count"))));

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).contains("unknown x name 'statusz'");
            assertThat(message).containsIgnoringCase("status");
        });
    }

    @Test
    void badYNameIsReportedWithTheAllowedMetricNames() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(kpi("orders:sales", "sum:total", "sum_totalz"))));

        assertThat(result.errors()).containsExactly(
                "w1: unknown y name 'sum_totalz'; allowed names: sum_total");
    }

    @Test
    void unknownAggregateSortIsRejectedExactlyLikeTheDataApiRejectsIt() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By status",
                        "orders:sales", List.of("status"), List.of("count"), Map.of(),
                        List.of(), "-bogus", null, "status", List.of("count"), null))));

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).contains("Unknown aggregate sort column 'bogus'");
        });
    }

    @Test
    void validAggregateSortPasses() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By status",
                        "orders:sales", List.of("status"), List.of("count"), Map.of(),
                        List.of(), "-count", null, "status", List.of("count"), null))));

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void hiddenColumnIsRejectedExactlyLikeTheDataApiRejectsIt() {
        DashboardValidationResult result = validator.validate(new DashboardSpec("Revenue",
                List.of(table("orders:sales", List.of("id", "secret")))));

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("unknown column 'secret'");
        });

        DashboardValidationResult aggregateResult = validator.validate(new DashboardSpec(
                "Revenue", List.of(kpi("orders:sales", "max:secret", "max_secret"))));

        assertThat(aggregateResult.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("unknown column 'secret'");
        });
    }

    @Test
    void structurallyInvalidSpecIsReturnedWithoutQueryChecks() {
        DashboardWidget unknownType = new DashboardWidget("w1", "pie-chart", "By status",
                "nope:nothing", List.of("status"), List.of("count"), Map.of(), List.of(),
                null, null, "status", List.of("count"), null);

        DashboardValidationResult result = validator.validate(
                new DashboardSpec("Revenue overview", List.of(unknownType)));

        assertThat(result.errors()).containsExactly(
                "w1: type must be one of kpi, bar-chart, line-chart, table, found 'pie-chart'");
    }

    @Test
    void toParametersBuildsTheMapTheEndpointsReceive() {
        DashboardWidget widget = new DashboardWidget("w1", DashboardWidget.TYPE_LINE_CHART,
                "By month", "orders:payments", List.of("paid_on:month"),
                List.of("count", "sum:amount"), Map.of("gte.paid_on", "2026-01-01"),
                List.of("id", "status"), "-paid_on", 24, "paid_on_month",
                List.of("count", "sum_amount"), null);

        Map<String, List<String>> parameters = WidgetQueryParameters.toParameters(widget);

        assertThat(parameters)
                .containsEntry("group", List.of("paid_on:month"))
                .containsEntry("metric", List.of("count,sum:amount"))
                .containsEntry("gte.paid_on", List.of("2026-01-01"))
                .containsEntry("fields", List.of("id,status"))
                .containsEntry("sort", List.of("-paid_on"))
                .containsEntry("limit", List.of("24"))
                .doesNotContainKeys("x", "y");
    }

    @Test
    void toParametersOmitsEmptyWidgetLists() {
        DashboardWidget widget = kpi("orders:sales", "count", "count");

        Map<String, List<String>> parameters = WidgetQueryParameters.toParameters(widget);

        assertThat(parameters).containsExactlyInAnyOrderEntriesOf(
                Map.of("metric", List.of("count")));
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
        }
    }
}
