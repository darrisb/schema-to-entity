package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AggregateBuilderTests {

    private static final EntityModel ORDERS = new EntityModel("ORDERS", "table", List.of(
            new ColumnModel("STATUS", "varchar(20)", ColumnCategory.TEXT, false),
            new ColumnModel("TOTAL", "numeric(12,2)", ColumnCategory.NUMBER, false),
            new ColumnModel("CREATED_AT", "timestamp", ColumnCategory.TIMESTAMP, false),
            new ColumnModel("REGION", "varchar(20)", ColumnCategory.TEXT, true),
            new ColumnModel("CHANNEL", "varchar(20)", ColumnCategory.TEXT, true)), List.of());

    @Test
    void countGroupedByStatusUsesDialectQuotingAndPaging() {
        AggregateSpec spec = spec(List.of("status"),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                List.of(), null, 25);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDERS, spec).sql()).isEqualTo(
                "SELECT \"STATUS\", COUNT(*) AS \"count\" FROM \"public\".\"ORDERS\""
                        + " GROUP BY \"STATUS\" ORDER BY \"count\" DESC LIMIT ?");

        SqlStatement sqlServer = new AggregateBuilder(DatabaseType.SQLSERVER, "sales", "dbo")
                .aggregate(ORDERS, spec);
        assertThat(sqlServer.sql()).isEqualTo(
                "SELECT [STATUS], COUNT(*) AS [count] FROM [sales].[dbo].[ORDERS]"
                        + " GROUP BY [STATUS] ORDER BY [count] DESC"
                        + " OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY");
        assertThat(sqlServer.parameters()).containsExactly(25);
    }

    @Test
    void sumAndAverageWithRangeFiltersBindValuesInOrder() {
        AggregateSpec spec = spec(List.of("status"), List.of(
                new AggregateSpec.Metric(AggregateSpec.Function.SUM, "total"),
                new AggregateSpec.Metric(AggregateSpec.Function.AVG, "total")),
                List.of(
                        new QuerySpec.RangeFilter("total", QuerySpec.RangeOperator.GTE,
                                new BigDecimal("10.00")),
                        new QuerySpec.RangeFilter("created_at", QuerySpec.RangeOperator.LT,
                                "2026-01-01T00:00:00")),
                new AggregateSpec.Sort("sum_total", QuerySpec.Direction.DESC), null);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDERS, spec);

        assertThat(statement.sql()).isEqualTo(
                "SELECT \"STATUS\", SUM(\"TOTAL\") AS \"sum_total\","
                        + " AVG(\"TOTAL\") AS \"avg_total\" FROM \"public\".\"ORDERS\""
                        + " WHERE \"TOTAL\" >= ? AND \"CREATED_AT\" < ?"
                        + " GROUP BY \"STATUS\" ORDER BY \"sum_total\" DESC");
        assertThat(statement.parameters()).containsExactly(
                new BigDecimal("10.00"), "2026-01-01T00:00:00");
    }

    @Test
    void sumOnlyWithoutSortOrdersByFirstMetricDescending() {
        AggregateSpec spec = spec(List.of("status"),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "total")),
                List.of(), null, null);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDERS, spec).sql()).isEqualTo(
                "SELECT \"STATUS\", SUM(\"TOTAL\") AS \"sum_total\""
                        + " FROM \"public\".\"ORDERS\" GROUP BY \"STATUS\""
                        + " ORDER BY \"sum_total\" DESC");
    }

    @Test
    void countColumnWithoutSortOrdersByItsAliasDescending() {
        AggregateSpec spec = spec(List.of("status"),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, "region")),
                List.of(), null, null);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDERS, spec).sql()).isEqualTo(
                "SELECT \"STATUS\", COUNT(\"REGION\") AS \"count_region\""
                        + " FROM \"public\".\"ORDERS\" GROUP BY \"STATUS\""
                        + " ORDER BY \"count_region\" DESC");
    }

    @Test
    void rejectsMetricAliasMatchingGroupColumnIgnoringCase() {
        EntityModel entity = new EntityModel("TOTALS", "table", List.of(
                new ColumnModel("SUM_TOTAL", "varchar(20)", ColumnCategory.TEXT, false),
                new ColumnModel("TOTAL", "numeric(12,2)", ColumnCategory.NUMBER, false)),
                List.of());
        AggregateSpec spec = spec(List.of("SUM_TOTAL"),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "TOTAL")),
                List.of(), null, null);

        assertThatThrownBy(() -> new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(entity, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sum_total")
                .hasMessageContaining("SUM_TOTAL");
    }

    @Test
    void rejectsSumOnTextAndFourthGroupColumn() {
        assertThatThrownBy(() -> new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDERS, spec(List.of("status"),
                        List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "status")),
                        List.of(), new AggregateSpec.Sort("sum_status", null), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not allowed");

        assertThatThrownBy(() -> spec(List.of("status", "region", "channel", "total"),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                List.of(), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("At most 3");
    }

    @Test
    void monthBucketGroupsByNativeExpressionInEveryDialect() {
        AggregateSpec spec = bucketSpec(DateBucket.MONTH, null);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " AS \"CREATED_AT_month\", COUNT(*) AS \"count\" FROM \"ORDERS\""
                        + " GROUP BY CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " ORDER BY \"CREATED_AT_month\" ASC");
        assertThat(new AggregateBuilder(DatabaseType.H2).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " AS \"CREATED_AT_month\", COUNT(*) AS \"count\" FROM \"ORDERS\""
                        + " GROUP BY CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " ORDER BY \"CREATED_AT_month\" ASC");
        assertThat(new AggregateBuilder(DatabaseType.MYSQL).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT CAST(DATE_FORMAT(`CREATED_AT`, '%Y-%m-01') AS DATE)"
                        + " AS `CREATED_AT_month`, COUNT(*) AS `count` FROM `ORDERS`"
                        + " GROUP BY CAST(DATE_FORMAT(`CREATED_AT`, '%Y-%m-01') AS DATE)"
                        + " ORDER BY `CREATED_AT_month` ASC");
        assertThat(new AggregateBuilder(DatabaseType.MARIADB).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT CAST(DATE_FORMAT(`CREATED_AT`, '%Y-%m-01') AS DATE)"
                        + " AS `CREATED_AT_month`, COUNT(*) AS `count` FROM `ORDERS`"
                        + " GROUP BY CAST(DATE_FORMAT(`CREATED_AT`, '%Y-%m-01') AS DATE)"
                        + " ORDER BY `CREATED_AT_month` ASC");
        assertThat(new AggregateBuilder(DatabaseType.SQLSERVER).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT DATEFROMPARTS(YEAR([CREATED_AT]), MONTH([CREATED_AT]), 1)"
                        + " AS [CREATED_AT_month], COUNT(*) AS [count] FROM [ORDERS]"
                        + " GROUP BY DATEFROMPARTS(YEAR([CREATED_AT]), MONTH([CREATED_AT]), 1)"
                        + " ORDER BY [CREATED_AT_month] ASC");
        assertThat(new AggregateBuilder(DatabaseType.ORACLE).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT TRUNC(\"CREATED_AT\", 'MM') AS \"CREATED_AT_month\","
                        + " COUNT(*) AS \"count\" FROM \"ORDERS\""
                        + " GROUP BY TRUNC(\"CREATED_AT\", 'MM')"
                        + " ORDER BY \"CREATED_AT_month\" ASC");
    }

    @Test
    void bucketedGroupOrdersByBucketAscendingInsteadOfCountDescending() {
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("status", null),
                        new AggregateSpec.Group("created_at", DateBucket.MONTH)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).aggregate(ORDERS, spec).sql())
                .isEqualTo("SELECT \"STATUS\","
                        + " CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " AS \"CREATED_AT_month\", COUNT(*) AS \"count\" FROM \"ORDERS\""
                        + " GROUP BY \"STATUS\","
                        + " CAST(DATE_TRUNC('month', \"CREATED_AT\") AS DATE)"
                        + " ORDER BY \"CREATED_AT_month\" ASC");
    }

    @Test
    void postgresqlQuarterAndYearBucketsTruncateViaDateTrunc() {
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDERS, bucketSpec(DateBucket.QUARTER, null)).sql())
                .contains("CAST(DATE_TRUNC('quarter', \"CREATED_AT\") AS DATE)")
                .contains("AS \"CREATED_AT_quarter\"")
                .contains("GROUP BY CAST(DATE_TRUNC('quarter', \"CREATED_AT\") AS DATE)");
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDERS, bucketSpec(DateBucket.YEAR, null)).sql())
                .contains("CAST(DATE_TRUNC('year', \"CREATED_AT\") AS DATE)")
                .contains("AS \"CREATED_AT_year\"")
                .contains("GROUP BY CAST(DATE_TRUNC('year', \"CREATED_AT\") AS DATE)");
    }

    @Test
    void everyDialectUsesTheDocumentedTemplateForEachBucket() {
        assertThat(DateBucketSql.expression(DatabaseType.MYSQL, "`c`", DateBucket.DAY))
                .isEqualTo("DATE(`c`)");
        assertThat(DateBucketSql.expression(DatabaseType.MARIADB, "`c`", DateBucket.QUARTER))
                .isEqualTo("MAKEDATE(YEAR(`c`), 1) + INTERVAL (QUARTER(`c`) - 1) QUARTER");
        assertThat(DateBucketSql.expression(DatabaseType.MYSQL, "`c`", DateBucket.YEAR))
                .isEqualTo("MAKEDATE(YEAR(`c`), 1)");
        assertThat(DateBucketSql.expression(DatabaseType.SQLSERVER, "[c]", DateBucket.DAY))
                .isEqualTo("CAST([c] AS DATE)");
        assertThat(DateBucketSql.expression(DatabaseType.SQLSERVER, "[c]", DateBucket.QUARTER))
                .isEqualTo("DATEFROMPARTS(YEAR([c]), (DATEPART(QUARTER, [c]) - 1) * 3 + 1, 1)");
        assertThat(DateBucketSql.expression(DatabaseType.SQLSERVER, "[c]", DateBucket.YEAR))
                .isEqualTo("DATEFROMPARTS(YEAR([c]), 1, 1)");
        assertThat(DateBucketSql.expression(DatabaseType.ORACLE, "\"c\"", DateBucket.DAY))
                .isEqualTo("TRUNC(\"c\")");
        assertThat(DateBucketSql.expression(DatabaseType.ORACLE, "\"c\"", DateBucket.QUARTER))
                .isEqualTo("TRUNC(\"c\", 'Q')");
        assertThat(DateBucketSql.expression(DatabaseType.ORACLE, "\"c\"", DateBucket.YEAR))
                .isEqualTo("TRUNC(\"c\", 'YYYY')");
        assertThat(DateBucketSql.expression(DatabaseType.H2, "\"c\"", DateBucket.DAY))
                .isEqualTo("CAST(DATE_TRUNC('day', \"c\") AS DATE)");
        assertThat(DateBucketSql.expression(DatabaseType.POSTGRESQL, "\"c\"", DateBucket.MONTH))
                .isEqualTo("CAST(DATE_TRUNC('month', \"c\") AS DATE)");
    }

    @Test
    void sortMayNameBucketOutputNameIgnoringCaseAndDirection() {
        AggregateSpec spec = bucketSpec(DateBucket.MONTH,
                new AggregateSpec.Sort("created_at_month", QuerySpec.Direction.DESC));

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDERS, spec).sql()).endsWith("ORDER BY \"CREATED_AT_month\" DESC");
    }

    @Test
    void unknownSortStillRejectedWithBucketedGroup() {
        AggregateSpec spec = bucketSpec(DateBucket.MONTH, new AggregateSpec.Sort("week", null));

        assertThatThrownBy(() -> new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDERS, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown aggregate sort column 'week'");
    }

    @Test
    void duplicateBucketOutputNameIsRejected() {
        EntityModel entity = new EntityModel("AUDIT", "table", List.of(
                new ColumnModel("CREATED_AT", "timestamp", ColumnCategory.TIMESTAMP, false),
                new ColumnModel("CREATED_AT_month", "varchar(20)", ColumnCategory.TEXT, false)),
                List.of());
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("CREATED_AT_month", null),
                        new AggregateSpec.Group("created_at", DateBucket.MONTH)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        assertThatThrownBy(() -> new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(entity, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate group output name")
                .hasMessageContaining("CREATED_AT_month");
    }

    @Test
    void duplicateBucketOutputNameIsRejectedWhenPlainGroupComesSecond() {
        EntityModel entity = new EntityModel("AUDIT", "table", List.of(
                new ColumnModel("CREATED_AT", "timestamp", ColumnCategory.TIMESTAMP, false),
                new ColumnModel("CREATED_AT_month", "varchar(20)", ColumnCategory.TEXT, false)),
                List.of());
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("created_at", DateBucket.MONTH),
                        new AggregateSpec.Group("CREATED_AT_month", null)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        assertThatThrownBy(() -> new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(entity, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate group output name")
                .hasMessageContaining("CREATED_AT_month");
    }

    @Test
    void metricAliasesStillResolveWithBucketedGroups() {
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("created_at", DateBucket.DAY)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null),
                        new AggregateSpec.Metric(AggregateSpec.Function.SUM, "total")),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL).metricAliases(ORDERS, spec))
                .containsExactly("count", "sum_total");
    }

    @Test
    void relatedGroupsAreRejectedUntilLinkingIsImplemented() {
        AggregateSpec spec = new AggregateSpec(
                List.of(new AggregateSpec.Group("STATUS", "name", null)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);
        AggregateBuilder builder = new AggregateBuilder(DatabaseType.POSTGRESQL);

        assertThatThrownBy(() -> builder.aggregate(ORDERS, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Grouping by a related table is not supported yet");
        assertThatThrownBy(() -> builder.metricAliases(ORDERS, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Grouping by a related table is not supported yet");
    }

    private static AggregateSpec bucketSpec(DateBucket bucket, AggregateSpec.Sort sort) {
        return new AggregateSpec(List.of(new AggregateSpec.Group("created_at", bucket)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), sort, null);
    }

    private static AggregateSpec spec(List<String> groups, List<AggregateSpec.Metric> metrics,
                                      List<QuerySpec.RangeFilter> ranges,
                                      AggregateSpec.Sort sort, Integer limit) {
        return new AggregateSpec(groups.stream()
                .map(group -> new AggregateSpec.Group(group, null)).toList(),
                metrics, Map.of(), Map.of(), Map.of(), Map.of(), ranges, sort, limit);
    }
}
