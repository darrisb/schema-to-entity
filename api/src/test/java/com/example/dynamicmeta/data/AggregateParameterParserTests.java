package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;
import org.junit.jupiter.api.Test;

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

    private AggregateSpec parse(String group) {
        return parser.parse(SALES, Map.of(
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
