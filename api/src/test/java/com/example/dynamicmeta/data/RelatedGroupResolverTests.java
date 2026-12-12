package com.example.dynamicmeta.data;

import java.time.Instant;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.graph.GraphRelationship;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraph;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RelatedGroupResolverTests {

    @TempDir
    Path tempDir;

    private static final EntityModel EXPENSES = new EntityModel("expenses", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("amount", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("cost_center", "varchar(40)", ColumnCategory.TEXT, true),
            new ColumnModel("department_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("order_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("created_at", "timestamp", ColumnCategory.TIMESTAMP, true)),
            List.of("id"));

    /** The same-source link target; a configured hidden column is absent here. */
    private static final EntityModel DEPARTMENTS = new EntityModel("departments", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("name", "varchar(80)", ColumnCategory.TEXT, false),
            new ColumnModel("opened_on", "date", ColumnCategory.DATE, true),
            new ColumnModel("budget", "numeric(12,2)", ColumnCategory.NUMBER, true)),
            List.of("id"));

    /** The cross-source link target, in another database. */
    private static final EntityModel ORDERS = new EntityModel("orders", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("customer_id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("order_date", "timestamp", ColumnCategory.TIMESTAMP, false),
            new ColumnModel("total", "numeric(12,2)", ColumnCategory.NUMBER, true)),
            List.of("id"));

    private static final EntityModel CUSTOMERS = new EntityModel("customers", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("region", "varchar(40)", ColumnCategory.TEXT, true)),
            List.of("id"));

    private static final SourceSchema OPERATIONS = new SourceSchema("postgresql", null, "public",
            Map.of("expenses", EXPENSES, "departments", DEPARTMENTS));
    private static final SourceSchema SALES = new SourceSchema("mysql", null, "sales",
            Map.of("orders", ORDERS, "customers", CUSTOMERS));

    private final AggregateParameterParser parser =
            new AggregateParameterParser(new QueryParameterParser(20, 200));

    private RelationshipExpander expander;
    private SchemaCache cache;

    @BeforeEach
    void setUp() {
        expander = mock(RelationshipExpander.class);
        cache = mock(SchemaCache.class);
        when(cache.get("operations")).thenReturn(OPERATIONS);
        when(cache.get("sales")).thenReturn(SALES);
        when(expander.resolve("operations", "expenses", "department_id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "department_id", "operations", "departments", "id"));
        when(expander.resolve("operations", "expenses", "order_id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "order_id", "sales", "orders", "id"));
        when(expander.resolve("sales", "orders", "customer_id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "customer_id", "sales", "customers", "id"));
    }

    @Test
    void sameSourceForeignKeyResolvesToAJoinPlan() {
        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("department_id->name"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.related()).isTrue();
            assertThat(group.sameSource()).isTrue();
            assertThat(group.targetSource()).isEqualTo("operations");
            assertThat(group.targetEntity().name()).isEqualTo("departments");
            assertThat(group.targetKey().name()).isEqualTo("id");
            assertThat(group.targetColumn().name()).isEqualTo("name");
            assertThat(group.group().outputName()).isEqualTo("department_id_name");
            assertThat(group.hops()).hasSize(1);
        });
    }

    @Test
    void relatedColumnResolvesCaseInsensitivelyToItsRealSpelling() {
        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("department_id->NAME"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.group().relatedColumn()).isEqualTo("NAME");
            assertThat(group.targetColumn().name()).isEqualTo("name");
        });
    }

    @Test
    void confirmedCrossSourceLinkResolvesToATwoStepPlan() {
        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("order_id->total"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.sameSource()).isFalse();
            assertThat(group.targetSource()).isEqualTo("sales");
            assertThat(group.targetEntity().name()).isEqualTo("orders");
            assertThat(group.targetKey().name()).isEqualTo("id");
            assertThat(group.targetColumn().name()).isEqualTo("total");
            assertThat(group.group().outputName()).isEqualTo("order_id_total");
            assertThat(group.hops()).hasSize(1);
        });
    }

    @Test
    void twoLinkSameSourceChainResolvesEveryHopAndFinalColumn() {
        EntityModel regions = new EntityModel("regions", "table", List.of(
                new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
                new ColumnModel("name", "varchar(40)", ColumnCategory.TEXT, true)),
                List.of("id"));
        SourceSchema source = new SourceSchema("postgresql", null, "public",
                Map.of("expenses", EXPENSES, "departments", DEPARTMENTS, "regions", regions));
        when(cache.get("operations")).thenReturn(source);
        when(expander.resolve("operations", "departments", "id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "id", "operations", "regions", "id"));

        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("department_id->id->name"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.sameSource()).isTrue();
            assertThat(group.targetEntity().name()).isEqualTo("regions");
            assertThat(group.targetKey().name()).isEqualTo("id");
            assertThat(group.targetColumn().name()).isEqualTo("name");
            assertThat(group.hops()).extracting(ResolvedHop::fromColumn)
                    .extracting(ColumnModel::name).containsExactly("department_id", "id");
        });
    }

    @Test
    void secondUnconfirmedHopNamesItsTableAndColumn() {
        when(expander.resolve("sales", "orders", "customer_id"))
                .thenThrow(new IllegalArgumentException("No usable relationship"));

        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("order_id->customer_id->region")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'orders.customer_id' has no declared or confirmed relationship; "
                        + "confirm one on the Relationships screen first");
    }

    @Test
    void chainIsCrossSourceWhenAnyHopLeavesTheBaseSource() {
        when(expander.resolve("operations", "departments", "id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "id", "sales", "orders", "id"));

        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("department_id->id->total"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.sameSource()).isFalse();
            assertThat(group.hops()).hasSize(2);
            assertThat(group.hops().get(1).targetSource()).isEqualTo("sales");
        });
    }

    @Test
    void proposedLinkIsRefusedWithTheRelationshipsScreenMessage() {
        SchemaGraphBuilder builder = mock(SchemaGraphBuilder.class);
        when(builder.sourceNames()).thenReturn(Set.of("operations", "sales"));
        when(builder.build(Set.of("operations", "sales"))).thenReturn(new SchemaGraph(
                Instant.EPOCH, List.of(), List.of(),
                List.of(relationship("operations:expenses.department_id",
                        "operations:departments.id", GraphRelationship.PROPOSED)),
                List.of()));
        RelatedGroupResolver resolver = new RelatedGroupResolver(
                new RelationshipExpander(builder, new OverlayStore(tempDir.resolve(
                        "overlay.json"))), cache);

        assertThatThrownBy(() -> resolver.resolve("operations", EXPENSES,
                spec("department_id->name")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'department_id' has no declared or confirmed relationship; "
                        + "confirm one on the Relationships screen first");
    }

    @Test
    void unknownTargetColumnIsRefused() {
        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("department_id->nam")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("departments has no column 'nam'");

        // A hidden column is absent from the cached model, so it fails here too.
        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("department_id->tax_id")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("departments has no column 'tax_id'");
    }

    @Test
    void missingRelationshipTargetKeyIsRefused() {
        when(expander.resolve("operations", "expenses", "department_id"))
                .thenReturn(new RelationshipExpander.Expansion(
                        "department_id", "operations", "departments", "acct_id"));

        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("department_id->name")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("departments has no column 'acct_id'");
    }

    @Test
    void crossSourceBucketResolvesToATwoStepPlan() {
        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("order_id->order_date:month"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.sameSource()).isFalse();
            assertThat(group.group().bucket()).isEqualTo(DateBucket.MONTH);
            assertThat(group.group().outputName()).isEqualTo("order_id_order_date_month");
        });
    }

    @Test
    void crossSourceBucketStillNeedsADateOrTimestampTargetColumn() {
        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("order_id->total:month")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Date bucket needs a date or timestamp column; 'total' is NUMBER");
    }

    @Test
    void crossSourceAvgIsRefusedWhileSumAndCountResolve() {
        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("order_id->total", "avg:amount")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("avg cannot be combined across databases; use sum and count");

        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("order_id->total", "sum:amount,count"));
        assertThat(plan).singleElement().satisfies(group ->
                assertThat(group.sameSource()).isFalse());
    }

    @Test
    void sameSourceBucketNeedsADateOrTimestampTargetColumn() {
        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES,
                spec("department_id->opened_on:month"));

        assertThat(plan).singleElement().satisfies(group -> {
            assertThat(group.sameSource()).isTrue();
            assertThat(group.group().bucket()).isEqualTo(DateBucket.MONTH);
            assertThat(group.group().outputName()).isEqualTo("department_id_opened_on_month");
        });

        assertThatThrownBy(() -> resolver().resolve("operations", EXPENSES,
                spec("department_id->name:month")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Date bucket needs a date or timestamp column; 'name' is TEXT");
    }

    @Test
    void plainGroupsPassThroughWithoutTouchingTheGraph() {
        AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                "group", List.of("cost_center,created_at:month"),
                "metric", List.of("count")));

        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES, spec);

        assertThat(plan).hasSize(2);
        assertThat(plan).allSatisfy(group -> {
            assertThat(group.related()).isFalse();
            assertThat(group.sameSource()).isFalse();
            assertThat(group.targetSource()).isNull();
            assertThat(group.targetEntity()).isNull();
            assertThat(group.targetKey()).isNull();
            assertThat(group.targetColumn()).isNull();
        });
        assertThat(plan.get(0).group().outputName()).isEqualTo("cost_center");
        assertThat(plan.get(1).group().outputName()).isEqualTo("created_at_month");
        verifyNoInteractions(expander);
    }

    @Test
    void groupsResolveInTheSpecOrder() {
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("created_at", DateBucket.MONTH),
                        new AggregateSpec.Group("department_id", "name", null),
                        new AggregateSpec.Group("amount", (DateBucket) null)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        List<ResolvedGroup> plan = resolver().resolve("operations", EXPENSES, spec);

        assertThat(plan).extracting(ResolvedGroup::group)
                .containsExactlyElementsOf(spec.groupBy());
        assertThat(plan.get(1).related()).isTrue();
        assertThat(plan.get(1).targetColumn().name()).isEqualTo("name");
    }

    @Test
    void aggregateRefusesRelatedGroupsWithoutGraph() throws Exception {
        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        DataQueryService service = new DataQueryService(mock(SourceRegistry.class), cache,
                new QueryParameterParser(properties), properties);

        assertThatThrownBy(() -> service.aggregate("operations", "expenses", Map.of(
                "group", List.of("department_id->name"),
                "metric", List.of("count"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("grouping by a related table needs graph-enabled: true");
    }

    @Test
    void aggregateIgnoresAnInjectedResolverWhileTheGraphIsDisabled() {
        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        DataQueryService service = new DataQueryService(mock(SourceRegistry.class), cache,
                new QueryParameterParser(properties), properties, () -> null, () -> resolver());

        assertThatThrownBy(() -> service.aggregate("operations", "expenses", Map.of(
                "group", List.of("department_id->name"),
                "metric", List.of("count"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("grouping by a related table needs graph-enabled: true");

        verifyNoInteractions(expander);
    }

    @Test
    void aggregateResolvesThroughTheResolverOnceTheGraphIsEnabled() throws Exception {
        SchemaToEntityProperties properties = new SchemaToEntityProperties();
        properties.setGraphEnabled(true);
        SourceRegistry registry = mock(SourceRegistry.class);
        DataSource baseConnection = mock(DataSource.class);
        when(baseConnection.getConnection()).thenThrow(new SQLException("no database in this test"));
        when(registry.get("operations")).thenReturn(baseConnection);
        DataQueryService service = new DataQueryService(registry, cache,
                new QueryParameterParser(properties), properties, () -> null, () -> resolver());

        // RG-004: a cross-source plan now runs the two-step read instead of
        // reaching AggregateBuilder (which still refuses one handed to it
        // directly), so the resolved plan leads to a base-database query.
        assertThatThrownBy(() -> service.aggregate("operations", "expenses", Map.of(
                "group", List.of("order_id->total"),
                "metric", List.of("count"))))
                .isInstanceOf(SQLException.class)
                .hasMessage("no database in this test");
        verify(expander).resolve("operations", "expenses", "order_id");
        verify(baseConnection).getConnection();
    }

    private RelatedGroupResolver resolver() {
        return new RelatedGroupResolver(expander, cache);
    }

    private AggregateSpec spec(String group, String... metrics) {
        return parser.parse(EXPENSES, Map.of(
                "group", List.of(group),
                "metric", metrics.length == 0 ? List.of("count") : List.of(metrics)));
    }

    private static GraphRelationship relationship(String from, String to, String status) {
        String origin = GraphRelationship.DECLARED.equals(status)
                ? GraphRelationship.DECLARED : GraphRelationship.INFERRED;
        return new GraphRelationship(from + "->" + to, from, to, origin,
                GraphRelationship.WITHIN_SOURCE, status, null, List.of());
    }
}
