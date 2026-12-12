package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateParameterParserTests {

    private static final EntityModel SALES = new EntityModel("sales", "table", List.of(
            new ColumnModel("status", "varchar(20)", ColumnCategory.TEXT, true),
            new ColumnModel("total", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("created_at", "timestamp", ColumnCategory.TIMESTAMP, true),
            new ColumnModel("sale_date", "date", ColumnCategory.DATE, true)), List.of());

    private static final EntityModel RELEASES = new EntityModel("releases", "table", List.of(
            new ColumnModel("release.desc", "varchar(200)", ColumnCategory.TEXT, true),
            new ColumnModel("version", "varchar(20)", ColumnCategory.TEXT, true)), List.of());

    private static final EntityModel EXPENSES = new EntityModel("expenses", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("amount", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("department_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("order_id", "bigint", ColumnCategory.NUMBER, true)), List.of());

    private static final EntityModel ORDERS = new EntityModel("orders", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("status", "varchar(20)", ColumnCategory.TEXT, true),
            new ColumnModel("note", "text", ColumnCategory.TEXT, true),
            new ColumnModel("customer_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("warehouse_id", "bigint", ColumnCategory.NUMBER, true),
            new ColumnModel("order_date", "date", ColumnCategory.DATE, true),
            new ColumnModel("created_at", "timestamp", ColumnCategory.TIMESTAMP, true)),
            List.of("id"));

    private final AggregateParameterParser parser =
            new AggregateParameterParser(new QueryParameterParser(20, 200));

    @Test
    void plainGroupStillParsesToColumnWithoutBucket() {
        AggregateSpec spec = parse("status");

        assertThat(spec.groupBy()).singleElement().satisfies(group -> {
            assertThat(group.column()).isEqualTo("status");
            assertThat(group.bucket()).isNull();
            assertThat(group.outputName()).isEqualTo("status");
        });
    }

    @Test
    void bucketGroupParsesToBucketWithCombinedOutputName() {
        AggregateSpec spec = parse("created_at:month");

        assertThat(spec.groupBy()).singleElement().satisfies(group -> {
            assertThat(group.column()).isEqualTo("created_at");
            assertThat(group.bucket()).isEqualTo(DateBucket.MONTH);
            assertThat(group.outputName()).isEqualTo("created_at_month");
        });
    }

    @Test
    void bucketNamesAreCaseInsensitiveAndAllFourAreAccepted() {
        assertThat(parse("created_at:MONTH").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.MONTH);
        assertThat(parse("created_at:Month").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.MONTH);
        assertThat(parse("created_at:day").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.DAY);
        assertThat(parse("sale_date:QUARTER").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.QUARTER);
        assertThat(parse("sale_date:year").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.YEAR);
    }

    @Test
    void unknownBucketIsRejected() {
        assertThatThrownBy(() -> parse("created_at:week"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown date bucket 'week'; use day, month, quarter or year");
    }

    @Test
    void bucketOnNonDateColumnIsRejected() {
        assertThatThrownBy(() -> parse("status:month"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Date bucket needs a date or timestamp column; 'status' is TEXT");

        assertThatThrownBy(() -> parse("total:day"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Date bucket needs a date or timestamp column; 'total' is NUMBER");
    }

    @Test
    void moreThanOneColonIsRejected() {
        assertThatThrownBy(() -> parse("a:b:c"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown date bucket 'b:c'; use day, month, quarter or year");
    }

    @Test
    void emptySidesAreRejected() {
        assertThatThrownBy(() -> parse(":month"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid group ':month'");

        assertThatThrownBy(() -> parse("created_at:"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid group 'created_at:'");
    }

    @Test
    void unknownColumnWithBucketStillReportsUnknownColumn() {
        assertThatThrownBy(() -> parse("nope:month"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown column 'nope'");
    }

    @Test
    void relatedGroupParsesToBaseAndRelatedColumns() {
        AggregateSpec spec = parseRelated("department_id->name");

        assertThat(spec.groupBy()).singleElement().satisfies(group -> {
            assertThat(group.column()).isEqualTo("department_id");
            assertThat(group.relatedColumn()).isEqualTo("name");
            assertThat(group.bucket()).isNull();
            assertThat(group.outputName()).isEqualTo("department_id_name");
        });
    }

    @Test
    void relatedGroupWithBucketParsesWithTheBucketUnvalidated() {
        AggregateSpec spec = parseRelated("order_id->order_date:month");

        assertThat(spec.groupBy()).singleElement().satisfies(group -> {
            assertThat(group.column()).isEqualTo("order_id");
            assertThat(group.relatedColumn()).isEqualTo("order_date");
            assertThat(group.bucket()).isEqualTo(DateBucket.MONTH);
            assertThat(group.outputName()).isEqualTo("order_id_order_date_month");
        });

        // The target column belongs to another entity, so even a bucket on a
        // text target column passes parsing; validity is checked at resolve.
        assertThat(parseRelated("department_id->name:month").groupBy().getFirst().bucket())
                .isEqualTo(DateBucket.MONTH);
    }

    @Test
    void relatedGroupChainCarriesIntermediateColumns() {
        AggregateSpec.Group group = parseRelated("order_id->customer_id->region")
                .groupBy().getFirst();

        assertThat(group.column()).isEqualTo("order_id");
        assertThat(group.via()).containsExactly("customer_id");
        assertThat(group.relatedColumn()).isEqualTo("region");
        assertThat(group.outputName()).isEqualTo("order_id_customer_id_region");
    }

    @Test
    void relatedGroupChainKeepsBucketOnFinalColumn() {
        AggregateSpec.Group group = parseRelated("order_id->customer_id->signup_date:month")
                .groupBy().getFirst();

        assertThat(group.via()).containsExactly("customer_id");
        assertThat(group.relatedColumn()).isEqualTo("signup_date");
        assertThat(group.bucket()).isEqualTo(DateBucket.MONTH);
        assertThat(group.outputName()).isEqualTo("order_id_customer_id_signup_date_month");
    }

    @Test
    void fourLinkGroupIsRejected() {
        assertThatThrownBy(() -> parseRelated("order_id->customer_id->sales_rep_id->manager_id->name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A link chain may have at most 3 links");
    }

    @Test
    void relatedGroupResolvesTheBaseColumnCaseInsensitively() {
        AggregateSpec spec = parseRelated("DEPARTMENT_ID->Name");

        assertThat(spec.groupBy()).singleElement().satisfies(group -> {
            assertThat(group.column()).isEqualTo("department_id");
            assertThat(group.relatedColumn()).isEqualTo("Name");
            assertThat(group.outputName()).isEqualTo("department_id_name");
        });
    }

    @Test
    void relatedGroupOnlyChecksThatTheBaseColumnExists() {
        assertThatThrownBy(() -> parseRelated("nope->name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown column 'nope'");
    }

    @Test
    void doubleArrowAndEmptyPartsAreRejected() {
        assertThat(parseRelated("order_id->customer_id->region").groupBy()).hasSize(1);
        assertThatThrownBy(() -> parseRelated("order_id->->region"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'order_id->->region'");
        assertThatThrownBy(() -> parseRelated("department_id->"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'department_id->'");
        assertThatThrownBy(() -> parseRelated("->name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group '->name'");
        assertThatThrownBy(() -> parseRelated("department_id->name:"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'department_id->name:'");
    }

    @Test
    void whitespaceAndMisplacedBucketInRelatedGroupsAreRejected() {
        assertThatThrownBy(() -> parseRelated("dept id->name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'dept id->name'");
        assertThatThrownBy(() -> parseRelated("department_id->dept name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'department_id->dept name'");
        assertThatThrownBy(() -> parseRelated("amount:sum->name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid group 'amount:sum->name'");
    }

    @Test
    void relatedGroupBucketNameMustStillBeKnown() {
        assertThatThrownBy(() -> parseRelated("order_id->order_date:week"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown date bucket 'week'; use day, month, quarter or year");
    }

    @Test
    void sortCanSelectARelatedGroupByItsOutputName() {
        AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                "group", List.of("department_id->name"),
                "metric", List.of("count"),
                "sort", List.of("-department_id_name")));

        assertThat(spec.sort().column()).isEqualTo("department_id_name");
        assertThat(spec.sort().direction()).isEqualTo(QuerySpec.Direction.DESC);
    }

    @Test
    void bucketSortSuffixReachesSqlAsDescendingOrderOnBucketOutputName() {
        AggregateSpec spec = parseSorted("created_at:month", "created_at_month.desc");

        assertThat(spec.sort()).isNotNull();
        assertThat(spec.sort().column()).isEqualTo("created_at_month");
        assertThat(spec.sort().direction()).isEqualTo(QuerySpec.Direction.DESC);
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).aggregate(SALES, spec).sql())
                .endsWith("ORDER BY \"created_at_month\" DESC LIMIT ?");
    }

    @Test
    void sortSuffixesAreCaseInsensitiveAndLeadingSignsStillWork() {
        assertThat(parseSorted("created_at:month", "created_at_month.DESC").sort().column())
                .isEqualTo("created_at_month");
        assertThat(parseSorted("created_at:month", "created_at_month.DESC").sort().direction())
                .isEqualTo(QuerySpec.Direction.DESC);
        assertThat(parseSorted("created_at:month", "created_at_month.asc").sort().direction())
                .isEqualTo(QuerySpec.Direction.ASC);
        assertThat(parseSorted("created_at:month", "-created_at_month").sort().column())
                .isEqualTo("created_at_month");
        assertThat(parseSorted("created_at:month", "-created_at_month").sort().direction())
                .isEqualTo(QuerySpec.Direction.DESC);
    }

    @Test
    void sortExactlyMatchingADottedGroupNameKeepsTheFullColumn() {
        AggregateSpec spec = parseSorted(RELEASES, "release.desc", "count", "release.desc");

        assertThat(spec.sort().column()).isEqualTo("release.desc");
        assertThat(spec.sort().direction()).isEqualTo(QuerySpec.Direction.ASC);
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).aggregate(RELEASES, spec).sql())
                .endsWith("GROUP BY \"release.desc\" ORDER BY \"release.desc\" ASC LIMIT ?");
    }

    @Test
    void directionSuffixStillAppliesToADottedColumnName() {
        AggregateSpec descending = parseSorted(RELEASES, "release.desc", "count",
                "release.desc.desc");
        assertThat(descending.sort().column()).isEqualTo("release.desc");
        assertThat(descending.sort().direction()).isEqualTo(QuerySpec.Direction.DESC);

        AggregateSpec ascending = parseSorted(RELEASES, "release.desc", "count",
                "release.desc.ASC");
        assertThat(ascending.sort().column()).isEqualTo("release.desc");
        assertThat(ascending.sort().direction()).isEqualTo(QuerySpec.Direction.ASC);
    }

    @Test
    void sortExactlyMatchingADottedMetricAliasKeepsTheFullAlias() {
        AggregateSpec spec = parseSorted(RELEASES, "version", "count:release.desc",
                "count_release.desc");

        assertThat(spec.sort().column()).isEqualTo("count_release.desc");
        assertThat(spec.sort().direction()).isEqualTo(QuerySpec.Direction.ASC);
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).aggregate(RELEASES, spec).sql())
                .endsWith("ORDER BY \"count_release.desc\" ASC LIMIT ?");
    }

    @Test
    void relatedFilterKeyKeepsOperatorColumnsAndRawValueUnresolved() {
        AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                "metric", List.of("sum:amount"),
                "neq.order_id->status", List.of("cancelled")));

        assertThat(spec.relatedFilters()).singleElement().satisfies(filter -> {
            assertThat(filter.operator()).isEqualTo("neq");
            assertThat(filter.column()).isEqualTo("order_id");
            assertThat(filter.relatedColumn()).isEqualTo("status");
            assertThat(filter.rawValue()).isEqualTo("cancelled");
        });
        // Taken out of the parameters before the normal filter parser ran, so
        // nothing of it reached the ordinary filter maps.
        assertThat(spec.equals()).isEmpty();
        assertThat(spec.notEquals()).isEmpty();
        assertThat(spec.ranges()).isEmpty();
    }

    @Test
    void relatedFilterChainCarriesIntermediateColumns() {
        AggregateSpec.RelatedFilter filter = parseFilter(EXPENSES,
                "neq.order_id->customer_id->region", "West").relatedFilters().getFirst();

        assertThat(filter.column()).isEqualTo("order_id");
        assertThat(filter.via()).containsExactly("customer_id");
        assertThat(filter.relatedColumn()).isEqualTo("region");
    }

    @Test
    void fourLinkFilterIsRejected() {
        assertThatThrownBy(() -> parseFilter(EXPENSES,
                "neq.order_id->customer_id->sales_rep_id->manager_id->name", "West"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A link chain may have at most 3 links");
    }

    @Test
    void relatedFilterResolvesTheBaseColumnAndKeepsTheTargetAsWritten() {
        AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                "metric", List.of("count"),
                "gte.DEPARTMENT_ID->Opened_On", List.of("2025-01-01")));

        assertThat(spec.relatedFilters()).singleElement().satisfies(filter -> {
            assertThat(filter.operator()).isEqualTo("gte");
            assertThat(filter.column()).isEqualTo("department_id");
            assertThat(filter.relatedColumn()).isEqualTo("Opened_On");
            assertThat(filter.rawValue()).isEqualTo("2025-01-01");
        });
    }

    @Test
    void everyKnownOperatorIsAcceptedForARelatedFilter() {
        for (String operator : List.of("eq", "neq", "gt", "gte", "lt", "lte", "contains",
                "isnull")) {
            AggregateSpec spec = parser.parse(EXPENSES, Map.of(
                    "metric", List.of("count"),
                    operator + ".order_id->status", List.of("paid")));

            assertThat(spec.relatedFilters()).singleElement()
                    .satisfies(filter -> assertThat(filter.operator()).isEqualTo(operator));
        }
    }

    @Test
    void unknownRelatedFilterOperatorIsRejected() {
        assertThatThrownBy(() -> parseFilter(EXPENSES, "between.order_id->status", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown filter operator 'between'");
        assertThatThrownBy(() -> parseFilter(EXPENSES, "order_id->status", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown filter operator 'order_id->status'");
    }

    @Test
    void relatedFilterOnlyChecksThatTheBaseColumnExists() {
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.nope->status", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown column 'nope'");
    }

    @Test
    void doubleArrowAndEmptyOrPaddedNamesAreRejected() {
        assertThat(parseFilter(EXPENSES, "eq.order_id->customer_id->region", "West")
                .relatedFilters()).hasSize(1);
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.order_id->->region", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid related filter 'eq.order_id->->region'");
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.order_id->", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid related filter 'eq.order_id->'");
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.->status", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid related filter 'eq.->status'");
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.dept id->status", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid related filter 'eq.dept id->status'");
        assertThatThrownBy(() -> parseFilter(EXPENSES, "eq.order_id->dept name", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid related filter 'eq.order_id->dept name'");
    }

    @Test
    void relatedFilterWithTwoValuesIsRejected() {
        assertThatThrownBy(() -> parser.parse(EXPENSES, Map.of(
                "metric", List.of("count"),
                "neq.order_id->status", List.of("cancelled", "paid"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Query parameter 'neq.order_id->status' may be given only once");
    }

    @Test
    void normalFiltersAreUnchangedByRelatedFilterParsing() {
        AggregateSpec spec = parser.parse(ORDERS, Map.of(
                "metric", List.of("count"),
                "eq.status", List.of("paid"),
                "contains.note", List.of("ri"),
                "isnull.customer_id", List.of("false"),
                "gte.order_date", List.of("2025-01-01")));

        assertThat(spec.relatedFilters()).isEmpty();
        assertThat(spec.equals()).containsExactly(Map.entry("status", "paid"));
        assertThat(spec.contains()).containsExactly(Map.entry("note", "ri"));
        assertThat(spec.nullChecks()).containsExactly(Map.entry("customer_id", false));
        assertThat(spec.ranges()).singleElement().satisfies(range -> {
            assertThat(range.column()).isEqualTo("order_date");
            assertThat(range.operator()).isEqualTo(QuerySpec.RangeOperator.GTE);
        });
    }

    @Test
    void filterLimitCountsRelatedFiltersTogetherWithNormalOnes() {
        Map<String, List<String>> nineNormalFilters = new LinkedHashMap<>();
        nineNormalFilters.put("eq.id", List.of("1"));
        nineNormalFilters.put("eq.status", List.of("paid"));
        nineNormalFilters.put("contains.note", List.of("ri"));
        nineNormalFilters.put("neq.customer_id", List.of("7"));
        nineNormalFilters.put("gt.order_date", List.of("2024-01-01"));
        nineNormalFilters.put("lt.order_date", List.of("2026-01-01"));
        nineNormalFilters.put("isnull.status", List.of("false"));
        nineNormalFilters.put("gte.created_at", List.of("2025-01-01T00:00:00"));
        nineNormalFilters.put("lt.created_at", List.of("2026-01-01T00:00:00"));

        Map<String, List<String>> atTheLimit = new LinkedHashMap<>(nineNormalFilters);
        atTheLimit.put("eq.warehouse_id->capacity", List.of("12"));
        assertThat(parser.parse(ORDERS, parameters(atTheLimit)).relatedFilters()).hasSize(1);

        Map<String, List<String>> overTheLimit = new LinkedHashMap<>(atTheLimit);
        overTheLimit.put("neq.customer_id->region", List.of("West"));
        assertThatThrownBy(() -> parser.parse(ORDERS, parameters(overTheLimit)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("At most 10 filters are allowed");
    }

    private AggregateSpec parseFilter(EntityModel entity, String key, String value) {
        return parser.parse(entity, Map.of(
                "metric", List.of("count"),
                key, List.of(value)));
    }

    private static Map<String, List<String>> parameters(Map<String, List<String>> filters) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("metric", List.of("count"));
        parameters.putAll(filters);
        return parameters;
    }

    private AggregateSpec parse(String group) {
        return parser.parse(SALES, Map.of(
                "group", List.of(group),
                "metric", List.of("count")));
    }

    private AggregateSpec parseRelated(String group) {
        return parser.parse(EXPENSES, Map.of(
                "group", List.of(group),
                "metric", List.of("count")));
    }

    private AggregateSpec parseSorted(String group, String sort) {
        return parser.parse(SALES, Map.of(
                "group", List.of(group),
                "metric", List.of("count"),
                "sort", List.of(sort)));
    }

    private AggregateSpec parseSorted(EntityModel entity, String group, String metric,
                                      String sort) {
        return parser.parse(entity, Map.of(
                "group", List.of(group),
                "metric", List.of(metric),
                "sort", List.of(sort)));
    }
}
