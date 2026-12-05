package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Pure builder for safe, read-only grouped aggregate SELECT statements.
 * Metric aliases are {@code count} for {@code COUNT(*)} and
 * {@code <function>_<column>} for column metrics, including
 * {@code count_<column>} for {@code COUNT(column)}.
 * <p>
 * A group may carry a {@link DateBucket}: it then selects the bucket
 * expression (the first day of the period) {@code AS} its output name and
 * repeats the expression in GROUP BY, because SQL Server cannot group by an
 * alias. Bucketed groups default to chronological order instead of the
 * count-descending default.
 */
public final class AggregateBuilder {

    private final DatabaseType databaseType;
    private final SelectBuilder sql;

    public AggregateBuilder(DatabaseType databaseType, String catalog, String schema) {
        this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
        this.sql = new SelectBuilder(databaseType, catalog, schema);
    }

    public AggregateBuilder(DatabaseType databaseType, String schema) {
        this(databaseType, null, schema);
    }

    public AggregateBuilder(DatabaseType databaseType) {
        this(databaseType, null, null);
    }

    public SqlStatement aggregate(EntityModel entity, AggregateSpec spec) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");

        List<ResolvedGroup> groups = resolveGroups(entity, spec);
        List<ResolvedMetric> metrics = spec.metrics().stream()
                .map(metric -> resolveMetric(entity, metric)).toList();
        ensureUniqueOutputNames(groups, metrics);

        List<String> selections = new ArrayList<>();
        List<String> groupTerms = new ArrayList<>();
        for (ResolvedGroup group : groups) {
            String expression = groupExpression(group);
            groupTerms.add(expression);
            selections.add(group.bucket() == null ? expression
                    : expression + " AS " + sql.quote(group.outputName()));
        }
        metrics.stream().map(this::metricSql).forEach(selections::add);

        List<Object> parameters = new ArrayList<>();
        StringBuilder statement = new StringBuilder("SELECT ")
                .append(String.join(", ", selections))
                .append(" FROM ").append(sql.qualifiedTable(entity));
        sql.appendWhere(statement, entity, spec.equals(), spec.notEquals(), spec.contains(),
                spec.nullChecks(), spec.ranges(), parameters);
        if (!groupTerms.isEmpty()) {
            statement.append(" GROUP BY ").append(String.join(", ", groupTerms));
        }
        appendOrderBy(statement, groups, metrics, spec.sort());
        sql.appendPaging(statement, spec.limit(), null, parameters);
        return new SqlStatement(statement.toString(), parameters);
    }

    /**
     * Returns the metric aliases produced by {@link #aggregate(EntityModel, AggregateSpec)},
     * resolved against the entity's discovered column spelling.
     */
    public List<String> metricAliases(EntityModel entity, AggregateSpec spec) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");

        List<ResolvedGroup> groups = resolveGroups(entity, spec);
        List<ResolvedMetric> metrics = spec.metrics().stream()
                .map(metric -> resolveMetric(entity, metric)).toList();
        ensureUniqueOutputNames(groups, metrics);
        return metrics.stream().map(ResolvedMetric::alias).toList();
    }

    private List<ResolvedGroup> resolveGroups(EntityModel entity, AggregateSpec spec) {
        for (AggregateSpec.Group group : spec.groupBy()) {
            if (group.relatedColumn() != null) {
                throw new IllegalArgumentException(
                        "Grouping by a related table is not supported yet");
            }
        }
        return spec.groupBy().stream()
                .map(group -> new ResolvedGroup(
                        sql.resolveColumn(entity, group.column()), group.bucket()))
                .toList();
    }

    /** Quoted column for plain groups, bucket expression for bucketed ones. */
    private String groupExpression(ResolvedGroup group) {
        String quoted = sql.quote(group.column());
        return group.bucket() == null ? quoted
                : DateBucketSql.expression(databaseType, quoted, group.bucket());
    }

    private ResolvedMetric resolveMetric(EntityModel entity, AggregateSpec.Metric metric) {
        if (metric.function() == AggregateSpec.Function.COUNT && metric.column() == null) {
            return new ResolvedMetric(metric.function(), null, "count");
        }
        String column = sql.resolveColumn(entity, metric.column());
        ColumnModel model = entity.columns().stream()
                .filter(candidate -> candidate.name().equals(column)).findFirst().orElseThrow();
        boolean allowed = switch (metric.function()) {
            case COUNT -> true;
            case SUM, AVG -> model.category() == ColumnCategory.NUMBER;
            case MIN, MAX -> model.category() == ColumnCategory.NUMBER
                    || model.category() == ColumnCategory.DATE
                    || model.category() == ColumnCategory.TIMESTAMP;
        };
        if (!allowed) {
            throw new IllegalArgumentException(metric.function().name().toLowerCase(Locale.ROOT)
                    + " is not allowed for " + model.category() + " column '" + column + "'");
        }
        String alias = metric.function().name().toLowerCase(Locale.ROOT) + "_"
                + column.toLowerCase(Locale.ROOT);
        return new ResolvedMetric(metric.function(), column, alias);
    }

    private String metricSql(ResolvedMetric metric) {
        String argument = metric.column() == null ? "*" : sql.quote(metric.column());
        return metric.function().name() + "(" + argument + ") AS " + sql.quote(metric.alias());
    }

    private void appendOrderBy(StringBuilder statement, List<ResolvedGroup> groups,
                               List<ResolvedMetric> metrics, AggregateSpec.Sort requested) {
        if (requested == null) {
            // Chronological order reads better than count-descending for date
            // buckets, so the first bucketed group wins the default sort.
            String bucket = groups.stream()
                    .filter(group -> group.bucket() != null)
                    .map(ResolvedGroup::outputName)
                    .findFirst().orElse(null);
            if (bucket != null) {
                appendOrderBy(statement, bucket, QuerySpec.Direction.ASC);
                return;
            }
            ResolvedMetric count = metrics.stream()
                    .filter(metric -> metric.alias().equalsIgnoreCase("count"))
                    .findFirst().orElse(null);
            if (count != null) {
                appendOrderBy(statement, count.alias(), QuerySpec.Direction.DESC);
            } else if (!metrics.isEmpty()) {
                appendOrderBy(statement, metrics.getFirst().alias(), QuerySpec.Direction.DESC);
            } else if (!groups.isEmpty()) {
                appendOrderBy(statement, groups.getFirst().outputName(), QuerySpec.Direction.ASC);
            }
            return;
        }

        String name = requested.column();
        String resolved = groups.stream()
                .map(ResolvedGroup::outputName)
                .filter(outputName -> outputName.equalsIgnoreCase(name)).findFirst()
                .orElseGet(() -> metrics.stream().map(ResolvedMetric::alias)
                        .filter(alias -> alias.equalsIgnoreCase(name)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Unknown aggregate sort column '" + name + "'")));
        appendOrderBy(statement, resolved, requested.effectiveDirection());
    }

    private void appendOrderBy(StringBuilder statement, String column,
                               QuerySpec.Direction direction) {
        statement.append(" ORDER BY ").append(sql.quote(column))
                .append(direction == QuerySpec.Direction.DESC ? " DESC" : " ASC");
    }

    private static void ensureUniqueOutputNames(List<ResolvedGroup> groups,
                                                List<ResolvedMetric> metrics) {
        Set<String> groupNames = new HashSet<>();
        Set<String> bucketNames = new HashSet<>();
        for (ResolvedGroup group : groups) {
            String name = lower(group.outputName());
            // Plain duplicate columns behaved this way before buckets existed
            // and stay as they were, but a generated bucket output name must
            // not collide with any other group name, whichever group comes
            // first.
            boolean collision = group.bucket() != null
                    ? !groupNames.add(name)
                    : bucketNames.contains(name);
            if (collision) {
                throw new IllegalArgumentException(
                        "Duplicate group output name '" + group.outputName() + "'");
            }
            groupNames.add(name);
            if (group.bucket() != null) {
                bucketNames.add(name);
            }
        }
        Set<String> aliases = new HashSet<>();
        for (ResolvedMetric metric : metrics) {
            String normalizedAlias = lower(metric.alias());
            if (!aliases.add(normalizedAlias)) {
                throw new IllegalArgumentException("Duplicate metric alias '" + metric.alias() + "'");
            }
            groups.stream().filter(group -> lower(group.outputName()).equals(normalizedAlias))
                    .findFirst().ifPresent(group -> {
                        throw new IllegalArgumentException("Metric alias '" + metric.alias()
                                + "' conflicts with group column '" + group.outputName() + "'");
                    });
        }
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private record ResolvedGroup(String column, DateBucket bucket) {

        /** Name this group is returned under: the column, or {@code column_bucket}. */
        String outputName() {
            return bucket == null ? column : column + "_" + lower(bucket.name());
        }
    }

    private record ResolvedMetric(AggregateSpec.Function function, String column, String alias) {}
}
