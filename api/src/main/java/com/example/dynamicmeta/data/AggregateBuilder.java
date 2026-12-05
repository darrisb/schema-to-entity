package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <p>
 * A group may also be related: it reads a column of a linked table. When a
 * {@link ResolvedGroup} plan marks such a group as staying inside one source,
 * the statement aliases the base table {@code b}, adds one {@code LEFT JOIN}
 * per distinct relationship column (aliases {@code j1}, {@code j2}, ...),
 * qualifies every base column reference with {@code b.} and selects the
 * joined expression {@code AS} its output name
 * {@code fk_column_target_column[_bucket]}. A two-argument call resolves no
 * links, so it keeps rejecting related groups; cross-source plans are executed
 * in two steps by {@link DataQueryService} and refused here. A spec carrying a
 * related filter — one naming a column of a linked table — is refused here as
 * well, until the step that turns such a filter into a join or a lookup exists.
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
        return aggregate(entity, spec, plainPlan(spec));
    }

    /**
     * Builds the statement for the spec's groups as resolved plans. Plain
     * groups read the base entity's columns; same-source related groups join
     * the linked table. A cross-source plan is refused with an
     * {@link IllegalStateException} until {@link DataQueryService} runs it in
     * two steps.
     */
    public SqlStatement aggregate(EntityModel entity, AggregateSpec spec,
                                  List<ResolvedGroup> resolved) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");
        Plan plan = buildPlan(entity, spec, resolved);

        List<String> selections = new ArrayList<>();
        List<String> groupTerms = new ArrayList<>();
        for (GroupTerm group : plan.groups()) {
            groupTerms.add(group.expression());
            selections.add(!plan.joined() && group.bucket() == null ? group.expression()
                    : group.expression() + " AS " + sql.quote(group.outputName()));
        }
        plan.metrics().stream()
                .map(metric -> metricSql(metric, plan.baseAlias()))
                .forEach(selections::add);

        List<Object> parameters = new ArrayList<>();
        StringBuilder statement = new StringBuilder("SELECT ")
                .append(String.join(", ", selections))
                .append(" FROM ").append(sql.qualifiedTable(entity));
        if (plan.joined()) {
            statement.append(" b");
            for (Join join : plan.joins()) {
                statement.append(" LEFT JOIN ").append(sql.qualifiedTable(join.target()))
                        .append(' ').append(join.alias())
                        .append(" ON ").append(join.alias()).append('.')
                        .append(sql.quote(join.key().name()))
                        .append(" = b.").append(sql.quote(join.baseColumn()));
            }
        }
        sql.appendWhere(statement, entity, spec.equals(), spec.notEquals(), spec.contains(),
                spec.nullChecks(), spec.ranges(), parameters, plan.joined() ? "b" : null);
        if (!groupTerms.isEmpty()) {
            statement.append(" GROUP BY ").append(String.join(", ", groupTerms));
        }
        appendOrderBy(statement, plan.groups(), plan.metrics(), spec.sort());
        sql.appendPaging(statement, spec.limit(), null, parameters);
        return new SqlStatement(statement.toString(), parameters);
    }

    /**
     * Returns the metric aliases produced by
     * {@link #aggregate(EntityModel, AggregateSpec)}, resolved against the
     * entity's discovered column spelling.
     */
    public List<String> metricAliases(EntityModel entity, AggregateSpec spec) {
        return metricAliases(entity, spec, plainPlan(spec));
    }

    /** The metric aliases of a statement built from resolved group plans. */
    public List<String> metricAliases(EntityModel entity, AggregateSpec spec,
                                      List<ResolvedGroup> resolved) {
        return buildPlan(entity, spec, resolved).metrics().stream()
                .map(ResolvedMetric::alias).toList();
    }

    /**
     * Pass-through plans for a spec whose groups all read the base entity.
     * The two-argument entry points resolve no links, so a related group can
     * only come from a caller that resolved one and is rejected here.
     */
    private static List<ResolvedGroup> plainPlan(AggregateSpec spec) {
        for (AggregateSpec.Group group : spec.groupBy()) {
            if (group.relatedColumn() != null) {
                throw new IllegalArgumentException(
                        "Grouping by a related table is not supported yet");
            }
        }
        return spec.groupBy().stream().map(ResolvedGroup::plain).toList();
    }

    /**
     * Turns the plans into one build: the group terms (with the base-table
     * alias once any join exists), the metrics and the joins, with the output
     * names checked against each other exactly as before.
     */
    private Plan buildPlan(EntityModel entity, AggregateSpec spec, List<ResolvedGroup> resolved) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(resolved, "resolved");
        if (!spec.relatedFilters().isEmpty()) {
            // RF-001 parses related filters; turning one into a join or a lookup
            // comes with the step that resolves it.
            throw new IllegalArgumentException(
                    "Filtering by a related table is not supported yet");
        }

        Map<String, Join> joins = new LinkedHashMap<>();
        for (ResolvedGroup plan : resolved) {
            if (!plan.related()) {
                continue;
            }
            if (!plan.sameSource()) {
                throw new IllegalStateException(
                        "cross-source groups are planned by DataQueryService");
            }
            if (plan.targetEntity() == null || plan.targetKey() == null
                    || plan.targetColumn() == null) {
                throw new IllegalStateException("Related group '" + plan.group().outputName()
                        + "' was resolved without its join target");
            }
            String baseColumn = sql.resolveColumn(entity, plan.group().column());
            joins.computeIfAbsent(baseColumn.toLowerCase(Locale.ROOT), name -> new Join(
                    "j" + (joins.size() + 1), plan.targetEntity(), plan.targetKey(), baseColumn));
        }

        String baseAlias = joins.isEmpty() ? "" : "b.";
        List<GroupTerm> groups = new ArrayList<>(resolved.size());
        for (ResolvedGroup plan : resolved) {
            AggregateSpec.Group group = plan.group();
            DateBucket bucket = group.bucket();
            if (plan.related()) {
                Join join = joins.get(
                        sql.resolveColumn(entity, group.column()).toLowerCase(Locale.ROOT));
                String target = plan.targetColumn().name();
                String reference = join.alias() + "." + sql.quote(target);
                groups.add(new GroupTerm(bucket == null ? reference
                                : DateBucketSql.expression(databaseType, reference, bucket),
                        join.baseColumn() + "_" + lower(target)
                                + (bucket == null ? "" : "_" + lower(bucket.name())),
                        bucket));
            } else {
                String column = sql.resolveColumn(entity, group.column());
                String quoted = baseAlias + sql.quote(column);
                groups.add(new GroupTerm(bucket == null ? quoted
                                : DateBucketSql.expression(databaseType, quoted, bucket),
                        bucket == null ? column : column + "_" + lower(bucket.name()), bucket));
            }
        }
        List<ResolvedMetric> metrics = spec.metrics().stream()
                .map(metric -> resolveMetric(entity, metric)).toList();
        ensureUniqueOutputNames(groups, metrics);
        return new Plan(List.copyOf(groups), metrics, List.copyOf(joins.values()), baseAlias);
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

    /** COUNT(*) is never qualified; column metrics read the base alias if one is used. */
    private String metricSql(ResolvedMetric metric, String baseAlias) {
        String argument = metric.column() == null ? "*" : baseAlias + sql.quote(metric.column());
        return metric.function().name() + "(" + argument + ") AS " + sql.quote(metric.alias());
    }

    private void appendOrderBy(StringBuilder statement, List<GroupTerm> groups,
                               List<ResolvedMetric> metrics, AggregateSpec.Sort requested) {
        if (requested == null) {
            // Chronological order reads better than count-descending for date
            // buckets, so the first bucketed group wins the default sort —
            // including a bucket over a joined column.
            String bucket = groups.stream()
                    .filter(group -> group.bucket() != null)
                    .map(GroupTerm::outputName)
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
                .map(GroupTerm::outputName)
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

    private static void ensureUniqueOutputNames(List<GroupTerm> groups,
                                                List<ResolvedMetric> metrics) {
        Set<String> groupNames = new HashSet<>();
        Set<String> bucketNames = new HashSet<>();
        for (GroupTerm group : groups) {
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

    /** One group rendered for the statement: expression, output name and bucket. */
    private record GroupTerm(String expression, String outputName, DateBucket bucket) {
    }

    /** One linked table joined under its alias on the base relationship column. */
    private record Join(String alias, EntityModel target, ColumnModel key, String baseColumn) {
    }

    /** A fully resolved build: groups and metrics, the joins they need, and the base-column prefix. */
    private record Plan(List<GroupTerm> groups, List<ResolvedMetric> metrics, List<Join> joins,
                        String baseAlias) {

        boolean joined() {
            return !joins.isEmpty();
        }
    }

    private record ResolvedMetric(AggregateSpec.Function function, String column, String alias) {}
}
