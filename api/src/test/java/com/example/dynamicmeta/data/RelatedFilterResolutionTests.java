package com.example.dynamicmeta.data;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RF-002: a related filter ({@code operator.fk_column->target_column})
 * resolves through the same link lookup as a related group, and its raw value
 * converts with the target column's type by exactly the rules normal filters
 * follow. Only resolution here — no SQL, that comes with execution.
 */
class RelatedFilterResolutionTests {

    private static final EntityModel EXPENSES = new EntityModel("expenses", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("amount", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("department_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("order_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("vendor_id", "bigint", ColumnCategory.NUMBER, true)),
            List.of("id"));

    /** The same-source link target; a configured hidden column is absent here. */
    private static final EntityModel DEPARTMENTS = new EntityModel("departments", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("name", "varchar(80)", ColumnCategory.TEXT, false),
            new ColumnModel("opened_on", "date", ColumnCategory.DATE, true),
            new ColumnModel("budget", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("active", "boolean", ColumnCategory.BOOLEAN, true)),
            List.of("id"));

    /** The cross-source link target, in another database; like the demo seed. */
    private static final EntityModel ORDERS = new EntityModel("orders", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("order_date", "date", ColumnCategory.DATE, false),
            new ColumnModel("status", "varchar(20)", ColumnCategory.TEXT, false),
            new ColumnModel("total", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("created_at", "timestamp", ColumnCategory.TIMESTAMP, true)),
            List.of("id"));

    private static final SourceSchema OPERATIONS = new SourceSchema("postgresql", null, "public",
            Map.of("expenses", EXPENSES, "departments", DEPARTMENTS));
    private static final SourceSchema SALES = new SourceSchema("mysql", null, "sales",
            Map.of("orders", ORDERS));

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
        when(expander.resolve("operations", "expenses", "vendor_id"))
                .thenThrow(new IllegalArgumentException("No usable relationship for vendor_id"));
    }

    @Test
    void sameSourceFilterResolvesToAJoinedPredicatePlan() {
        AggregateSpec parsed = spec("eq.department_id->NAME=Hardware");
        List<ResolvedFilter> plan = resolver().resolveFilters("operations", EXPENSES, parsed);

        assertThat(plan).singleElement().satisfies(filter -> {
            assertThat(filter.sameSource()).isTrue();
            assertThat(filter.targetSource()).isEqualTo("operations");
            assertThat(filter.targetEntity().name()).isEqualTo("departments");
            assertThat(filter.targetKey().name()).isEqualTo("id");
            assertThat(filter.targetColumn().name()).isEqualTo("name");
            assertThat(filter.value()).isEqualTo("Hardware");
            assertThat(filter.key()).isEqualTo("department_id->name");
            assertThat(filter.filter()).isSameAs(parsed.relatedFilters().getFirst());
        });
    }

    @Test
    void crossSourceFilterResolvesAgainstTheOtherDatabase() {
        List<ResolvedFilter> plan = resolver().resolveFilters("operations", EXPENSES,
                spec("neq.order_id->status=cancelled"));

        assertThat(plan).singleElement().satisfies(filter -> {
            assertThat(filter.sameSource()).isFalse();
            assertThat(filter.targetSource()).isEqualTo("sales");
            assertThat(filter.targetEntity().name()).isEqualTo("orders");
            assertThat(filter.targetKey().name()).isEqualTo("id");
            assertThat(filter.targetColumn().name()).isEqualTo("status");
            assertThat(filter.value()).isEqualTo("cancelled");
        });
    }

    @Test
    void gteOnADateColumnConvertsToLocalDate() {
        List<ResolvedFilter> plan = resolver().resolveFilters("operations", EXPENSES,
                spec("gte.department_id->opened_on=2025-01-01"));

        assertThat(plan).singleElement().satisfies(filter ->
                assertThat(filter.value()).isEqualTo(LocalDate.of(2025, 1, 1)));
    }

    @Test
    void valuesConvertWithTheTargetColumnTypeLikeNormalFilters() {
        List<ResolvedFilter> plan = resolver().resolveFilters("operations", EXPENSES,
                spec("gte.order_id->total=100",
                        "lt.order_id->created_at=2026-01-15T10:30:00Z",
                        "eq.department_id->active=TRUE",
                        "isnull.department_id->budget=false"));

        assertThat(plan).hasSize(4);
        assertThat(plan.get(0).value()).isEqualTo(new BigDecimal("100"));
        assertThat(plan.get(1).value()).isEqualTo(Instant.parse("2026-01-15T10:30:00Z"));
        assertThat(plan.get(2).value()).isEqualTo(Boolean.TRUE);
        assertThat(plan.get(3).value()).isEqualTo(Boolean.FALSE);
        assertThat(plan).extracting(filter -> filter.filter().operator())
                .containsExactly("gte", "lt", "eq", "isnull");
    }

    @Test
    void containsOnANumberColumnIsRejected() {
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("contains.order_id->total=12")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("contains filter is only supported for TEXT columns, "
                        + "not 'order_id->total'");
    }

    @Test
    void rangeOperatorOnATextColumnIsRejected() {
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("gt.order_id->status=paid")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Range filter is only supported for NUMBER, DATE and TIMESTAMP "
                        + "columns, not 'order_id->status'");
    }

    @Test
    void conversionFailureNamesTheRelatedKey() {
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("gte.department_id->opened_on=15/01/2026")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid value '15/01/2026' for column 'department_id->opened_on'");
    }

    @Test
    void unknownRelationshipIsRefusedWithTheRelationshipsScreenMessage() {
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("eq.vendor_id->status=ok")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'vendor_id' has no declared or confirmed relationship; "
                        + "confirm one on the Relationships screen first");
    }

    @Test
    void unknownOrHiddenTargetColumnIsRefused() {
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("eq.department_id->nam=Hardware")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("departments has no column 'nam'");

        // A hidden column is absent from the cached model, so it fails here too.
        assertThatThrownBy(() -> resolver().resolveFilters("operations", EXPENSES,
                spec("eq.department_id->tax_id=123")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("departments has no column 'tax_id'");
    }

    @Test
    void aSpecWithoutRelatedFiltersResolvesEmptyWithoutTouchingTheGraph() {
        AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                "metric", List.of("sum:amount"),
                "eq.amount", List.of("10"),
                "group", List.of("department_id")));

        assertThat(resolver().resolveFilters("operations", EXPENSES, spec)).isEmpty();
        verifyNoInteractions(expander);
    }

    @Test
    void theOrderItemsExampleResolvesGroupAndFiltersTogether() {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("group", List.of("order_id->order_date:month"));
        parameters.put("metric", List.of("sum:amount"));
        parameters.put("neq.order_id->status", List.of("cancelled"));
        parameters.put("gte.order_id->order_date", List.of("2025-01-01"));
        parameters.put("lt.order_id->order_date", List.of("2026-01-01"));
        AggregateSpec spec = parser.parse(EXPENSES, parameters);

        RelatedGroupResolver resolver = resolver();
        List<ResolvedGroup> groups = resolver.resolve("operations", EXPENSES, spec);
        List<ResolvedFilter> filters = resolver.resolveFilters("operations", EXPENSES, spec);

        assertThat(groups).singleElement().satisfies(group -> {
            assertThat(group.related()).isTrue();
            assertThat(group.sameSource()).isFalse();
            assertThat(group.group().outputName()).isEqualTo("order_id_order_date_month");
        });
        assertThat(filters).hasSize(3);
        assertThat(filters).allSatisfy(filter -> {
            assertThat(filter.sameSource()).isFalse();
            assertThat(filter.targetSource()).isEqualTo("sales");
        });
        assertThat(filters.get(0).value()).isEqualTo("cancelled");
        assertThat(filters.get(1).value()).isEqualTo(LocalDate.of(2025, 1, 1));
        assertThat(filters.get(2).value()).isEqualTo(LocalDate.of(2026, 1, 1));
    }

    private RelatedGroupResolver resolver() {
        return new RelatedGroupResolver(expander, cache);
    }

    /** One metric spec carrying only the given {@code key=value} filter parameters. */
    private AggregateSpec spec(String... filters) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("metric", List.of("sum:amount"));
        for (String filter : filters) {
            int equals = filter.indexOf('=');
            parameters.put(filter.substring(0, equals), List.of(filter.substring(equals + 1)));
        }
        return parser.parse(EXPENSES, parameters);
    }
}
