package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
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

    private static final EntityModel EXPENSES = new EntityModel("expenses", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("amount", "numeric(12,2)", ColumnCategory.NUMBER, true),
            new ColumnModel("status", "varchar(20)", ColumnCategory.TEXT, false),
            new ColumnModel("department_id", "bigint", ColumnCategory.NUMBER, true)), List.of("id"));

    private static final EntityModel DEPARTMENTS = new EntityModel("departments", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("name", "varchar(80)", ColumnCategory.TEXT, false),
            new ColumnModel("opened_on", "date", ColumnCategory.DATE, true)), List.of("id"));

    private static final EntityModel ORDER_ITEMS = new EntityModel("order_items", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("order_id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("line_total", "numeric(12,2)", ColumnCategory.NUMBER, true)),
            List.of("id"));

    private static final EntityModel LINKED_ORDERS = new EntityModel("orders", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("order_date", "timestamp", ColumnCategory.TIMESTAMP, false),
            new ColumnModel("customer_id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("status", "varchar(20)", ColumnCategory.TEXT, false)),
            List.of("id"));

    private static final EntityModel CUSTOMERS = new EntityModel("customers", "table", List.of(
            new ColumnModel("id", "bigint", ColumnCategory.NUMBER, false),
            new ColumnModel("region", "varchar(20)", ColumnCategory.TEXT, false)),
            List.of("id"));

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

    @Test
    void sameSourceRelatedGroupLeftJoinsTargetAndQualifiesBaseColumns() {
        AggregateSpec.Group group = new AggregateSpec.Group("department_id", "name", null);
        AggregateSpec spec = new AggregateSpec(List.of(group),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "amount")),
                Map.of("status", "paid"), Map.of(), Map.of(), Map.of(), List.of(), null, null);
        List<ResolvedGroup> resolved = List.of(sameSourceLink(group, DEPARTMENTS, "id", "name"));

        SqlStatement postgres = new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(EXPENSES, spec, resolved);
        assertThat(postgres.sql()).isEqualTo(
                "SELECT j1.\"name\" AS \"department_id_name\","
                        + " SUM(b.\"amount\") AS \"sum_amount\""
                        + " FROM \"public\".\"expenses\" b"
                        + " LEFT JOIN \"public\".\"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " WHERE b.\"status\" = ? GROUP BY j1.\"name\""
                        + " ORDER BY \"sum_amount\" DESC");
        assertThat(postgres.parameters()).containsExactly("paid");

        SqlStatement sqlServer = new AggregateBuilder(DatabaseType.SQLSERVER, "ops", "dbo")
                .aggregate(EXPENSES, spec, resolved);
        assertThat(sqlServer.sql()).isEqualTo(
                "SELECT j1.[name] AS [department_id_name],"
                        + " SUM(b.[amount]) AS [sum_amount]"
                        + " FROM [ops].[dbo].[expenses] b"
                        + " LEFT JOIN [ops].[dbo].[departments] j1 ON j1.[id] = b.[department_id]"
                        + " WHERE b.[status] = ? GROUP BY j1.[name]"
                        + " ORDER BY [sum_amount] DESC");
        assertThat(sqlServer.parameters()).containsExactly("paid");
    }

    @Test
    void bucketedRelatedGroupOrdersChronologicallyByItsBucket() {
        AggregateSpec.Group group =
                new AggregateSpec.Group("order_id", "order_date", DateBucket.MONTH);
        AggregateSpec spec = new AggregateSpec(List.of(group),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "line_total")),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDER_ITEMS, spec,
                        List.of(sameSourceLink(group, LINKED_ORDERS, "id", "order_date")));

        assertThat(statement.sql()).isEqualTo(
                "SELECT CAST(DATE_TRUNC('month', j1.\"order_date\") AS DATE)"
                        + " AS \"order_id_order_date_month\","
                        + " SUM(b.\"line_total\") AS \"sum_line_total\""
                        + " FROM \"public\".\"order_items\" b"
                        + " LEFT JOIN \"public\".\"orders\" j1 ON j1.\"id\" = b.\"order_id\""
                        + " GROUP BY CAST(DATE_TRUNC('month', j1.\"order_date\") AS DATE)"
                        + " ORDER BY \"order_id_order_date_month\" ASC");
    }

    @Test
    void plainGroupsAndFiltersAreQualifiedInsideAJoinStatement() {
        AggregateSpec.Group status = new AggregateSpec.Group("status", null);
        AggregateSpec.Group department = new AggregateSpec.Group("department_id", "name", null);
        AggregateSpec spec = new AggregateSpec(List.of(status, department),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of("status", "paid"), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec,
                        List.of(ResolvedGroup.plain(status),
                                sameSourceLink(department, DEPARTMENTS, "id", "name")));

        assertThat(statement.sql()).isEqualTo(
                "SELECT b.\"status\" AS \"status\", j1.\"name\" AS \"department_id_name\","
                        + " COUNT(*) AS \"count\""
                        + " FROM \"expenses\" b"
                        + " LEFT JOIN \"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " WHERE b.\"status\" = ?"
                        + " GROUP BY b.\"status\", j1.\"name\" ORDER BY \"count\" DESC");
    }

    @Test
    void twoRelatedGroupsOnOneRelationshipColumnShareOneJoin() {
        AggregateSpec.Group name = new AggregateSpec.Group("department_id", "name", null);
        AggregateSpec.Group opened =
                new AggregateSpec.Group("department_id", "opened_on", DateBucket.MONTH);
        AggregateSpec spec = new AggregateSpec(List.of(name, opened),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec,
                        List.of(sameSourceLink(name, DEPARTMENTS, "id", "name"),
                                sameSourceLink(opened, DEPARTMENTS, "id", "opened_on")));

        assertThat(statement.sql()).isEqualTo(
                "SELECT j1.\"name\" AS \"department_id_name\","
                        + " CAST(DATE_TRUNC('month', j1.\"opened_on\") AS DATE)"
                        + " AS \"department_id_opened_on_month\", COUNT(*) AS \"count\""
                        + " FROM \"expenses\" b"
                        + " LEFT JOIN \"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " GROUP BY j1.\"name\","
                        + " CAST(DATE_TRUNC('month', j1.\"opened_on\") AS DATE)"
                        + " ORDER BY \"department_id_opened_on_month\" ASC");
    }

    @Test
    void relatedGroupsSortByOutputNameAndKeepMetricAliases() {
        AggregateSpec.Group group = new AggregateSpec.Group("department_id", "name", null);
        AggregateSpec spec = new AggregateSpec(List.of(group),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null),
                        new AggregateSpec.Metric(AggregateSpec.Function.SUM, "amount")),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(),
                new AggregateSpec.Sort("department_id_name", QuerySpec.Direction.DESC), null);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec, List.of(sameSourceLink(group, DEPARTMENTS, "id", "name")));

        assertThat(statement.sql()).endsWith("ORDER BY \"department_id_name\" DESC");
        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL)
                .metricAliases(EXPENSES, spec, List.of(sameSourceLink(group, DEPARTMENTS, "id", "name"))))
                .containsExactly("count", "sum_amount");
    }

    @Test
    void crossSourcePlansAreRefusedByTheBuilder() {
        AggregateSpec.Group group = new AggregateSpec.Group("department_id", "name", null);
        AggregateSpec spec = new AggregateSpec(List.of(group),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);
        List<ResolvedGroup> resolved = List.of(new ResolvedGroup(group, "sales", DEPARTMENTS,
                discoveredColumn(DEPARTMENTS, "id"), discoveredColumn(DEPARTMENTS, "name"), false));
        AggregateBuilder builder = new AggregateBuilder(DatabaseType.POSTGRESQL);

        assertThatThrownBy(() -> builder.aggregate(EXPENSES, spec, resolved))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cross-source groups are planned by DataQueryService");
        assertThatThrownBy(() -> builder.metricAliases(EXPENSES, spec, resolved))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cross-source groups are planned by DataQueryService");
    }

    @Test
    void relatedFiltersAreRefusedUntilSomethingResolvesThem() {
        AggregateSpec spec = new AggregateSpec(List.of(new AggregateSpec.Group("status", null)),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null,
                List.of(new AggregateSpec.RelatedFilter("neq", "order_id", "status", "cancelled")));
        AggregateBuilder builder = new AggregateBuilder(DatabaseType.POSTGRESQL);

        assertThatThrownBy(() -> builder.aggregate(EXPENSES, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Filtering by a related table is not supported yet");
        assertThatThrownBy(() -> builder.metricAliases(EXPENSES, spec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Filtering by a related table is not supported yet");
        assertThatThrownBy(() -> builder.aggregate(EXPENSES, spec,
                List.of(ResolvedGroup.plain(new AggregateSpec.Group("status", null)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Filtering by a related table is not supported yet");
    }

    @Test
    void relatedFilterOnAGroupedLinkColumnReusesItsJoin() {
        // The batch example: order_items sums line_total per order month,
        // excluding cancelled orders and keeping one year of dated orders.
        AggregateSpec.Group grouped =
                new AggregateSpec.Group("order_id", "order_date", DateBucket.MONTH);
        AggregateSpec.RelatedFilter notCancelled =
                new AggregateSpec.RelatedFilter("neq", "order_id", "status", "cancelled");
        AggregateSpec.RelatedFilter since =
                new AggregateSpec.RelatedFilter("gte", "order_id", "order_date", "2025-01-01");
        AggregateSpec spec = new AggregateSpec(List.of(grouped),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "line_total")),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null,
                List.of(notCancelled, since));
        List<ResolvedGroup> groups =
                List.of(sameSourceLink(grouped, LINKED_ORDERS, "id", "order_date"));
        List<ResolvedFilter> filters = List.of(
                sameSourceFilter(notCancelled, LINKED_ORDERS, "id", "status", "cancelled"),
                sameSourceFilter(since, LINKED_ORDERS, "id", "order_date",
                        LocalDate.of(2025, 1, 1)));

        SqlStatement postgres = new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDER_ITEMS, spec, groups, filters);
        assertThat(postgres.sql()).isEqualTo(
                "SELECT CAST(DATE_TRUNC('month', j1.\"order_date\") AS DATE)"
                        + " AS \"order_id_order_date_month\","
                        + " SUM(b.\"line_total\") AS \"sum_line_total\""
                        + " FROM \"public\".\"order_items\" b"
                        + " LEFT JOIN \"public\".\"orders\" j1 ON j1.\"id\" = b.\"order_id\""
                        + " WHERE (j1.\"status\" <> ? OR j1.\"status\" IS NULL)"
                        + " AND j1.\"order_date\" >= ?"
                        + " GROUP BY CAST(DATE_TRUNC('month', j1.\"order_date\") AS DATE)"
                        + " ORDER BY \"order_id_order_date_month\" ASC");
        assertThat(postgres.parameters()).containsExactly("cancelled", LocalDate.of(2025, 1, 1));

        SqlStatement sqlServer = new AggregateBuilder(DatabaseType.SQLSERVER, "sales", "dbo")
                .aggregate(ORDER_ITEMS, spec, groups, filters);
        assertThat(sqlServer.sql()).isEqualTo(
                "SELECT DATEFROMPARTS(YEAR(j1.[order_date]), MONTH(j1.[order_date]), 1)"
                        + " AS [order_id_order_date_month],"
                        + " SUM(b.[line_total]) AS [sum_line_total]"
                        + " FROM [sales].[dbo].[order_items] b"
                        + " LEFT JOIN [sales].[dbo].[orders] j1 ON j1.[id] = b.[order_id]"
                        + " WHERE (j1.[status] <> ? OR j1.[status] IS NULL)"
                        + " AND j1.[order_date] >= ?"
                        + " GROUP BY DATEFROMPARTS(YEAR(j1.[order_date]),"
                        + " MONTH(j1.[order_date]), 1)"
                        + " ORDER BY [order_id_order_date_month] ASC");
        assertThat(sqlServer.parameters()).containsExactly("cancelled", LocalDate.of(2025, 1, 1));

        assertThat(new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .metricAliases(ORDER_ITEMS, spec, groups, filters))
                .containsExactly("sum_line_total");
    }

    @Test
    void relatedNeqFilterKeepsRowsWithNoMatchingRelatedRecord() {
        // expenses.department_id is nullable, so an expense without a
        // department joins to a NULL name. That expense is not in the excluded
        // department, so the neq must keep it: the clause is
        // (<> ? OR IS NULL), not a plain <>, and the value binds exactly once.
        AggregateSpec.RelatedFilter notTools =
                new AggregateSpec.RelatedFilter("neq", "department_id", "name", "tools");
        AggregateSpec spec = new AggregateSpec(List.of(),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null,
                List.of(notTools));
        List<ResolvedFilter> filters = List.of(
                sameSourceFilter(notTools, DEPARTMENTS, "id", "name", "tools"));

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec, List.of(), filters);

        assertThat(statement.sql()).isEqualTo(
                "SELECT COUNT(*) AS \"count\" FROM \"expenses\" b"
                        + " LEFT JOIN \"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " WHERE (j1.\"name\" <> ? OR j1.\"name\" IS NULL)"
                        + " ORDER BY \"count\" DESC");
        assertThat(statement.parameters()).containsExactly("tools");
    }

    @Test
    void relatedFiltersWithoutAGroupedLinkColumnAddTheirOwnJoin() {
        AggregateSpec.Group status = new AggregateSpec.Group("status", null);
        AggregateSpec.RelatedFilter office =
                new AggregateSpec.RelatedFilter("eq", "department_id", "name", "office");
        AggregateSpec.RelatedFilter opened =
                new AggregateSpec.RelatedFilter("isnull", "department_id", "opened_on", "true");
        AggregateSpec spec = new AggregateSpec(List.of(status),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "amount")),
                Map.of("status", "paid"), Map.of(), Map.of(), Map.of(), List.of(), null, null,
                List.of(office, opened));
        List<ResolvedFilter> filters = List.of(
                sameSourceFilter(office, DEPARTMENTS, "id", "name", "office"),
                sameSourceFilter(opened, DEPARTMENTS, "id", "opened_on", Boolean.TRUE));

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec, List.of(ResolvedGroup.plain(status)), filters);

        // The base table is aliased exactly as for a related group; the base
        // filters keep their b. qualification and the bound values follow the
        // clause order: the base filter first, the join conditions after.
        assertThat(statement.sql()).isEqualTo(
                "SELECT b.\"status\" AS \"status\", SUM(b.\"amount\") AS \"sum_amount\""
                        + " FROM \"expenses\" b"
                        + " LEFT JOIN \"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " WHERE b.\"status\" = ? AND j1.\"name\" = ?"
                        + " AND j1.\"opened_on\" IS NULL"
                        + " GROUP BY b.\"status\" ORDER BY \"sum_amount\" DESC");
        assertThat(statement.parameters()).containsExactly("paid", "office");
    }

    @Test
    void containsRelatedFilterUsesTheSameEscapedLikePattern() {
        AggregateSpec.RelatedFilter name =
                new AggregateSpec.RelatedFilter("contains", "department_id", "name", "100%_off!");
        AggregateSpec spec = new AggregateSpec(List.of(),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null, List.of(name));
        List<ResolvedFilter> filters = List.of(sameSourceFilter(name, DEPARTMENTS, "id", "name",
                "100%_off!"));

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(EXPENSES, spec, List.of(), filters);

        assertThat(statement.sql()).isEqualTo(
                "SELECT COUNT(*) AS \"count\" FROM \"expenses\" b"
                        + " LEFT JOIN \"departments\" j1 ON j1.\"id\" = b.\"department_id\""
                        + " WHERE LOWER(j1.\"name\") LIKE LOWER(?) ESCAPE '!'"
                        + " ORDER BY \"count\" DESC");
        assertThat(statement.parameters()).containsExactly("%100!%!_off!!%");
    }

    @Test
    void sameSourceChainJoinsEachHopAndSharesThePrefixWithAFilter() {
        AggregateSpec.Group region = new AggregateSpec.Group("order_id",
                List.of("customer_id"), "region", null);
        AggregateSpec.RelatedFilter west = new AggregateSpec.RelatedFilter("eq", "order_id",
                List.of("customer_id"), "region", "West");
        AggregateSpec spec = new AggregateSpec(List.of(region),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.SUM, "line_total")),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null, List.of(west));
        List<ResolvedHop> hops = chainHops();
        List<ResolvedGroup> groups = List.of(new ResolvedGroup(region, "sales", CUSTOMERS,
                discoveredColumn(CUSTOMERS, "id"), discoveredColumn(CUSTOMERS, "region"), true,
                hops));
        List<ResolvedFilter> filters = List.of(new ResolvedFilter(west, "sales", CUSTOMERS,
                discoveredColumn(CUSTOMERS, "id"), discoveredColumn(CUSTOMERS, "region"), true,
                "West", hops));

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL, "public")
                .aggregate(ORDER_ITEMS, spec, groups, filters);

        assertThat(statement.sql()).isEqualTo(
                "SELECT j2.\"region\" AS \"order_id_customer_id_region\","
                        + " SUM(b.\"line_total\") AS \"sum_line_total\""
                        + " FROM \"public\".\"order_items\" b"
                        + " LEFT JOIN \"public\".\"orders\" j1 ON j1.\"id\" = b.\"order_id\""
                        + " LEFT JOIN \"public\".\"customers\" j2"
                        + " ON j2.\"id\" = j1.\"customer_id\""
                        + " WHERE j2.\"region\" = ? GROUP BY j2.\"region\""
                        + " ORDER BY \"sum_line_total\" DESC");
        assertThat(statement.parameters()).containsExactly("West");
    }

    @Test
    void sameSourceChainNeqFilterKeepsNullJoinedRows() {
        AggregateSpec.Group region = new AggregateSpec.Group("order_id",
                List.of("customer_id"), "region", null);
        AggregateSpec.RelatedFilter west = new AggregateSpec.RelatedFilter("neq", "order_id",
                List.of("customer_id"), "region", "West");
        AggregateSpec spec = new AggregateSpec(List.of(region),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null, List.of(west));
        List<ResolvedHop> hops = chainHops();
        ResolvedGroup group = new ResolvedGroup(region, "sales", CUSTOMERS,
                discoveredColumn(CUSTOMERS, "id"), discoveredColumn(CUSTOMERS, "region"), true,
                hops);
        ResolvedFilter filter = new ResolvedFilter(west, "sales", CUSTOMERS,
                discoveredColumn(CUSTOMERS, "id"), discoveredColumn(CUSTOMERS, "region"), true,
                "West", hops);

        SqlStatement statement = new AggregateBuilder(DatabaseType.POSTGRESQL)
                .aggregate(ORDER_ITEMS, spec, List.of(group), List.of(filter));

        assertThat(statement.sql()).contains("LEFT JOIN \"orders\" j1")
                .contains("LEFT JOIN \"customers\" j2")
                .doesNotContain("j3")
                .contains("(j2.\"region\" <> ? OR j2.\"region\" IS NULL)");
    }

    private static List<ResolvedHop> chainHops() {
        return List.of(
                new ResolvedHop("sales", ORDER_ITEMS, discoveredColumn(ORDER_ITEMS, "order_id"),
                        "sales", LINKED_ORDERS, discoveredColumn(LINKED_ORDERS, "id")),
                new ResolvedHop("sales", LINKED_ORDERS,
                        discoveredColumn(LINKED_ORDERS, "customer_id"), "sales", CUSTOMERS,
                        discoveredColumn(CUSTOMERS, "id")));
    }

    @Test
    void crossSourceFilterPlansAreRefusedByTheBuilder() {
        AggregateSpec.Group status = new AggregateSpec.Group("status", null);
        AggregateSpec.RelatedFilter office =
                new AggregateSpec.RelatedFilter("eq", "department_id", "name", "office");
        AggregateSpec spec = new AggregateSpec(List.of(status),
                List.of(new AggregateSpec.Metric(AggregateSpec.Function.COUNT, null)),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null, List.of(office));
        List<ResolvedFilter> crossSource = List.of(new ResolvedFilter(office, "sales",
                DEPARTMENTS, discoveredColumn(DEPARTMENTS, "id"),
                discoveredColumn(DEPARTMENTS, "name"), false, "office"));
        AggregateBuilder builder = new AggregateBuilder(DatabaseType.POSTGRESQL);

        assertThatThrownBy(() -> builder.aggregate(EXPENSES, spec,
                List.of(ResolvedGroup.plain(status)), crossSource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cross-source filters are planned by DataQueryService");
        assertThatThrownBy(() -> builder.metricAliases(EXPENSES, spec,
                List.of(ResolvedGroup.plain(status)), crossSource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("cross-source filters are planned by DataQueryService");
    }

    private static ResolvedGroup sameSourceLink(AggregateSpec.Group group, EntityModel target,
                                                String key, String column) {
        return new ResolvedGroup(group, "operations", target,
                discoveredColumn(target, key), discoveredColumn(target, column), true);
    }

    private static ResolvedFilter sameSourceFilter(AggregateSpec.RelatedFilter filter,
                                                   EntityModel target, String key, String column,
                                                   Object value) {
        return new ResolvedFilter(filter, "operations", target,
                discoveredColumn(target, key), discoveredColumn(target, column), true, value);
    }

    private static ColumnModel discoveredColumn(EntityModel entity, String name) {
        return entity.columns().stream()
                .filter(candidate -> candidate.name().equals(name)).findFirst().orElseThrow();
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
