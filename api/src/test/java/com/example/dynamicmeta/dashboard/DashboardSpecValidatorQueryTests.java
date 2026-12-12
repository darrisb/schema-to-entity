package com.example.dynamicmeta.dashboard;

import java.nio.file.Path;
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
import com.example.dynamicmeta.data.RelatedGroupResolver;
import com.example.dynamicmeta.data.RelationshipExpander;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    private static final String CRM_URL = "jdbc:h2:mem:ste_dashboard_query_crm;DB_CLOSE_DELAY=-1";
    /** The only link for expenses.customer_id is an unconfirmed cross-source proposal. */
    private static final String CUSTOMER_LINK =
            "orders:expenses.customer_id->crm:customers.id";
    private static final ConnectionStringParser PARSER = new ConnectionStringParser();
    private static final ConnectionPolicy POLICY = new ConnectionPolicy(List.of(), true);

    @TempDir
    Path tempDir;

    private SourceRegistry registry;
    private SchemaCache cache;
    private QueryParameterParser queryParameterParser;
    private OverlayStore overlay;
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
        properties.setGraphEnabled(true);

        registry = new SourceRegistry(DataSourceDefinitions.from(properties, PARSER, POLICY),
                new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60)),
                PARSER, Duration.ofSeconds(10));
        cache = new SchemaCache(registry,
                new SchemaDiscoveryService(null, properties, POLICY,
                        new JdbcConnectionFactory(Duration.ofSeconds(10), Duration.ofSeconds(60))),
                properties);
        queryParameterParser = new QueryParameterParser(properties);
        // RG-005: related groups resolve through the graph, wired as the
        // starter wires the validator: expander, then resolver, then validator.
        overlay = new OverlayStore(tempDir.resolve("overlay.json"));
        RelationshipExpander expander = new RelationshipExpander(
                new SchemaGraphBuilder(registry, cache), overlay);
        validator = new DashboardSpecValidator(cache, queryParameterParser,
                new RelatedGroupResolver(expander, cache));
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
        assertThat(result.missingLinks()).isEmpty();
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

    /** A valid bar-chart widget grouping by a related column with the given names. */
    private static DashboardWidget relatedBarChart(String entity, String group, String x,
                                                   String metric, String y) {
        return new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "Linked", entity,
                List.of(group), List.of(metric), Map.of(), List.of(), null, null,
                x, List.of(y), null);
    }

    @Test
    void relatedGroupThroughADeclaredForeignKeyIsAccepted() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                relatedBarChart("orders:expenses", "department_id->name",
                        "department_id_name", "sum:amount", "sum_amount")));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedDateBucketGroupIsAcceptedWithItsJoinedOutputName() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                new DashboardWidget("w1", DashboardWidget.TYPE_LINE_CHART, "By month",
                        "orders:expenses", List.of("department_id->opened_on:month"),
                        List.of("sum:amount"), Map.of(), List.of(), null, 24,
                        "department_id_opened_on_month", List.of("sum_amount"), null)));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedGroupChainRecognizesItsOutputName() {
        DashboardSpec spec = new DashboardSpec("Gross sales", List.of(
                new DashboardWidget("w1", DashboardWidget.TYPE_BAR_CHART, "By region",
                        "orders:order_items", List.of("order_id->customer_id->region"),
                        List.of("sum:line_total"), Map.of(), List.of(), null, null,
                        "order_id_customer_id_region", List.of("sum_line_total"), null)));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedGroupOverAProposedLinkIsRejectedWithTheResolverMessage() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                relatedBarChart("orders:expenses", "customer_id->name",
                        "customer_id_name", "count", "count")));

        DashboardValidationResult result = validator.validate(spec);

        // H2 reports the base column upper-cased, so the resolver names it that way.
        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("has no declared or confirmed"
                    + " relationship; confirm one on the Relationships screen first");
        });
        assertThat(result.missingLinks()).containsExactly("orders:expenses.customer_id");
    }

    @Test
    void relatedGroupMissingASecondHopReportsThatHop() {
        DashboardSpec spec = new DashboardSpec("Gross sales", List.of(
                relatedBarChart("orders:order_items", "order_id->status->region",
                        "order_id_status_region", "sum:line_total", "sum_line_total")));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).containsIgnoringCase("has no declared or confirmed"
                    + " relationship; confirm one on the Relationships screen first");
        });
        assertThat(result.missingLinks()).containsExactly("orders:orders.status");
    }

    @Test
    void relatedGroupOverAConfirmedCrossSourceLinkIsAccepted() {
        overlay.decide(CUSTOMER_LINK, "confirmed");
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                relatedBarChart("orders:expenses", "customer_id->name",
                        "customer_id_name", "count", "count")));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void unknownRelatedColumnOfALinkedTableIsRejectedWithTheResolverMessage() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                relatedBarChart("orders:expenses", "department_id->label",
                        "department_id_label", "count", "count")));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("has no column 'label'");
        });
    }

    @Test
    void relatedGroupWithoutAResolverIsRejectedLikeTheEndpointDoes() {
        DashboardSpecValidator withoutResolver =
                new DashboardSpecValidator(cache, queryParameterParser);
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                relatedBarChart("orders:expenses", "department_id->name",
                        "department_id_name", "count", "count")));

        DashboardValidationResult result = withoutResolver.validate(spec);

        assertThat(result.errors()).containsExactly(
                "w1: grouping by a related table needs graph-enabled: true");
    }

    /** Same widget with the given filters. */
    private static DashboardWidget filtered(DashboardWidget base, Map<String, String> filters) {
        return new DashboardWidget(base.id(), base.type(), base.title(), base.entity(),
                base.groupBy(), base.metrics(), filters, base.fields(), base.sort(),
                base.limit(), base.x(), base.y(), base.format());
    }

    @Test
    void relatedGroupAndRelatedFiltersOnOneLinkAreAccepted() {
        // The order_items case: grouped by the order's month, filtered by the
        // order's status and date window, all through the same declared link.
        DashboardSpec spec = new DashboardSpec("Spend", List.of(
                new DashboardWidget("w1", DashboardWidget.TYPE_LINE_CHART, "By month",
                        "orders:expenses", List.of("department_id->opened_on:month"),
                        List.of("sum:amount"),
                        Map.of("neq.department_id->name", "tools",
                                "gte.department_id->opened_on", "2025-01-01",
                                "lt.department_id->opened_on", "2026-01-01"),
                        List.of(), null, 24,
                        "department_id_opened_on_month", List.of("sum_amount"), null)));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedFilterThroughADeclaredForeignKeyIsAcceptedOnAKpi() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("neq.department_id->name", "tools"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedFilterChainIsAccepted() {
        DashboardSpec spec = new DashboardSpec("Gross sales", List.of(filtered(
                kpi("orders:order_items", "sum:line_total", "sum_line_total"),
                Map.of("eq.order_id->customer_id->region", "West"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedFilterOverAConfirmedCrossSourceLinkIsAccepted() {
        overlay.decide(CUSTOMER_LINK, "confirmed");
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("eq.customer_id->name", "Acme"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.isValid()).isTrue();
        assertThat(result.errors()).isEmpty();
    }

    @Test
    void relatedFilterOverAProposedLinkIsRejectedWithTheResolverMessage() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("eq.customer_id->name", "Acme"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("has no declared or confirmed"
                    + " relationship; confirm one on the Relationships screen first");
        });
    }

    @Test
    void unknownRelatedColumnInAFilterIsRejectedWithTheResolverMessage() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("eq.department_id->label", "tools"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("has no column 'label'");
        });
    }

    @Test
    void badRelatedFilterValueIsRejectedWithTheConversionMessage() {
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("gte.department_id->name", "5"))));

        DashboardValidationResult result = validator.validate(spec);

        assertThat(result.errors()).singleElement().satisfies(message -> {
            assertThat(message).startsWith("w1: ");
            assertThat(message).containsIgnoringCase("range filter is only supported");
        });
    }

    @Test
    void relatedFilterWithoutAResolverIsRejectedLikeTheEndpointDoes() {
        DashboardSpecValidator withoutResolver =
                new DashboardSpecValidator(cache, queryParameterParser);
        DashboardSpec spec = new DashboardSpec("Spend", List.of(filtered(
                kpi("orders:expenses", "sum:amount", "sum_amount"),
                Map.of("neq.department_id->name", "tools"))));

        DashboardValidationResult result = withoutResolver.validate(spec);

        assertThat(result.errors()).containsExactly(
                "w1: filtering by a related table needs graph-enabled: true");
    }

    @Test
    void relatedFilterOnATableWidgetIsRejected() {
        // Tables run plain row queries, which never join a linked table.
        DashboardWidget widget = new DashboardWidget("w1", DashboardWidget.TYPE_TABLE,
                "Expenses", "orders:expenses", List.of(), List.of(),
                Map.of("neq.department_id->name", "tools"), List.of("id", "amount"),
                null, null, null, List.of(), null);

        DashboardValidationResult result = validator.validate(
                new DashboardSpec("Spend", List.of(widget)));

        assertThat(result.errors()).containsExactly(
                "w1: related filters work on charts and KPIs, not tables");
    }

    @Test
    void interpretationFromUnknownEntityIsReported() {
        // The interpretation names a starting entity the data API does not
        // know; the error carries the interpretation prefix, like a widget's
        // unknown entity carries its id.
        DashboardInterpretation interpretation = new DashboardInterpretation(
                "Total spend by month", "sum of amount", "orders:receipts",
                List.of(), null, List.of());

        DashboardValidationResult result = validator.validate(
                new DashboardSpec(interpretation, "Spend",
                        List.of(kpi("orders:expenses", "sum:amount", "sum_amount"))));

        assertThat(result.errors()).containsExactly(
                "interpretation: unknown entity orders:receipts");
    }

    @Test
    void interpretationFromWithTextAfterTheEntityResolvesTheEntity() {
        DashboardInterpretation known = new DashboardInterpretation(
                "Total spend", "sum of amount", "orders:expenses amounts, grouped by month",
                List.of(), null, List.of());
        DashboardInterpretation unknown = new DashboardInterpretation(
                "Total spend", "sum of amount", "orders:receipts totals, by month",
                List.of(), null, List.of());

        assertThat(validator.validate(new DashboardSpec(known, "Spend",
                List.of(kpi("orders:expenses", "sum:amount", "sum_amount")))).errors()).isEmpty();
        assertThat(validator.validate(new DashboardSpec(unknown, "Spend",
                List.of(kpi("orders:expenses", "sum:amount", "sum_amount")))).errors())
                .containsExactly("interpretation: unknown entity orders:receipts");
    }

    @Test
    void interpretationFromWithoutSourceIsReported() {
        DashboardInterpretation interpretation = new DashboardInterpretation(
                "Total spend", "sum of amount", "expenses", List.of(), null, List.of());

        DashboardValidationResult result = validator.validate(
                new DashboardSpec(interpretation, "Spend",
                        List.of(kpi("orders:expenses", "sum:amount", "sum_amount"))));

        assertThat(result.errors()).containsExactly("interpretation: unknown entity expenses");
    }

    @Test
    void knownOrBlankInterpretationFromPassesQueryValidation() {
        // A known entity of either source resolves; absent or blank names no
        // entity and is not a query problem.
        DashboardWidget widget = kpi("orders:expenses", "sum:amount", "sum_amount");
        for (DashboardInterpretation interpretation : List.of(
                new DashboardInterpretation("Total spend", null, null, List.of(), null, List.of()),
                new DashboardInterpretation("Total spend", "sum of amount", "   ",
                        List.of(), null, List.of()),
                new DashboardInterpretation("Total spend", "sum of amount", "orders:expenses",
                        List.of(), null, List.of()),
                new DashboardInterpretation("Total spend", "sum of amount", "crm:customers",
                        List.of(), null, List.of()))) {
            DashboardValidationResult result = validator.validate(
                    new DashboardSpec(interpretation, "Spend", List.of(widget)));

            assertThat(result.errors()).isEmpty();
        }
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
            // RG-005: expenses carries a declared foreign key to departments
            // and a bare customer_id whose only link is a cross-source proposal.
            statement.execute("create table departments (id bigint primary key, "
                    + "name varchar(40), opened_on date)");
            statement.execute("insert into departments values "
                    + "(1, 'tools', date '2025-12-01'), (2, 'home', date '2026-01-15')");
            statement.execute("create table expenses (id bigint primary key, "
                    + "department_id bigint references departments(id), customer_id bigint, "
                    + "amount numeric(10,2), spent_on date)");
            statement.execute("insert into expenses values "
                    + "(1, 1, 1, 10.00, date '2026-01-05'),"
                    + "(2, 2, 2, 5.50, date '2026-02-10')");
            statement.execute("create table customers (id bigint primary key, "
                    + "region varchar(20))");
            statement.execute("create table orders (id bigint primary key, "
                    + "customer_id bigint references customers(id), "
                    + "status varchar(20), order_date date)");
            statement.execute("create table order_items (id bigint primary key, "
                    + "order_id bigint references orders(id), "
                    + "line_total numeric(10,2))");
        }
        JdbcDataSource crm = new JdbcDataSource();
        crm.setURL(CRM_URL);
        crm.setUser("sa");
        try (Connection connection = crm.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
            statement.execute("create table customers (id bigint primary key, name varchar(40))");
            statement.execute("insert into customers values (1, 'Acme'), (2, 'Globex')");
        }
    }
}
