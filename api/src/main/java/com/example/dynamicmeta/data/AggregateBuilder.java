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
 * in two steps by {@link DataQueryService} and refused here. A resolved
 * same-source {@link ResolvedFilter} (RF-003) becomes a condition on the
 * joined alias in the WHERE clause — reusing the join of a link column that is
 * also grouped, otherwise adding its own {@code LEFT JOIN} the same way groups
 * do — and its value is bound like any other filter; a related {@code neq}
 * additionally keeps rows whose join found no related record. A cross-source
 * filter plan arrives already run: {@link DataQueryService} looked its matching
 * target keys up in the other database and carries them as an internal
 * {@link AggregateSpec.InFilter} (RF-004), which becomes a bound {@code IN} on
 * the base link column — keys in chunks of at most 500, OR-ed inside one
 * parenthesised condition. Related filters that arrive unresolved, cross-source
 * filter plans, and cross-source group plans are refused here.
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
     * two steps. Without a resolved related-filter plan the spec's related
     * filters are refused, as nothing has turned one into a join yet.
     */
    public SqlStatement aggregate(EntityModel entity, AggregateSpec spec,
                                  List<ResolvedGroup> resolved) {
        return aggregate(entity, spec, resolved, List.of());
    }

    /**
     * Also applies the spec's related filters, given as same-source
     * {@link ResolvedFilter} plans: each becomes a condition on the joined
     * table's alias in the WHERE clause, reusing the join of a link column that
     * is also grouped and adding its own {@code LEFT JOIN} otherwise, exactly as
     * groups do. Values are bound parameters. A cross-source filter plan is
     * refused here: the service has already looked its target keys up in the
     * other database (RF-004) and hands the result in as an internal
     * {@link AggregateSpec.InFilter} on the spec, which binds onto the base
     * link column as the statement's {@code IN} condition.
     */
    public SqlStatement aggregate(EntityModel entity, AggregateSpec spec,
                                  List<ResolvedGroup> resolved, List<ResolvedFilter> filters) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");
        Plan plan = buildPlan(entity, spec, resolved, filters);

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
                        .append(" = ").append(join.parentAlias()).append('.')
                        .append(sql.quote(join.baseColumn()));
            }
        }
        sql.appendWhere(statement, entity, spec.equals(), spec.notEquals(), spec.contains(),
                spec.nullChecks(), spec.ranges(), parameters, plan.joined() ? "b" : null,
                plan.filters());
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
        return metricAliases(entity, spec, resolved, List.of());
    }

    /**
     * The metric aliases of a statement built from resolved group and filter
     * plans, so a spec carrying related filters is accepted exactly as
     * {@link #aggregate(EntityModel, AggregateSpec, List, List)} accepts it.
     */
    public List<String> metricAliases(EntityModel entity, AggregateSpec spec,
                                      List<ResolvedGroup> resolved, List<ResolvedFilter> filters) {
        return buildPlan(entity, spec, resolved, filters).metrics().stream()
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
     * alias once any join exists), the metrics, the joins the groups and the
     * same-source related filters need, and the filter conditions on their
     * aliases, with the output names checked against each other exactly as
     * before.
     */
    private Plan buildPlan(EntityModel entity, AggregateSpec spec, List<ResolvedGroup> resolved,
                           List<ResolvedFilter> filters) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(resolved, "resolved");
        Objects.requireNonNull(filters, "filters");
        if (!spec.relatedFilters().isEmpty() && filters.isEmpty()
                && spec.internalInFilters().isEmpty()) {
            // RF-001 parses related filters; only a caller that hands the
            // resolved plans along — or, for a cross-source link, the internal
            // IN filter its key lookup produced (RF-004) — may run one here.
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
            addJoins(entity, plan.group().column(), plan.hops(), plan.targetEntity(),
                    plan.targetKey(), joins);
        }

        // RF-003: each same-source related filter reads the alias of its link
        // column's join — the one a group already opened when the column is
        // both grouped and filtered — and becomes a condition bound later.
        List<SelectBuilder.FilterCondition> conditions = new ArrayList<>();
        for (ResolvedFilter plan : filters) {
            if (!plan.sameSource()) {
                throw new IllegalStateException(
                        "cross-source filters are planned by DataQueryService");
            }
            if (plan.targetEntity() == null || plan.targetKey() == null
                    || plan.targetColumn() == null) {
                throw new IllegalStateException("Related filter '" + plan.key()
                        + "' was resolved without its join target");
            }
            addJoins(entity, plan.filter().column(), plan.hops(), plan.targetEntity(),
                    plan.targetKey(), joins);
            Join join = joins.get(pathKey(plan.filter().column(), plan.hops()));
            conditions.add(new SelectBuilder.FilterCondition(
                    join.alias() + "." + sql.quote(plan.targetColumn().name()),
                    plan.filter().operator(), plan.value()));
        }

        String baseAlias = joins.isEmpty() ? "" : "b.";

        // RF-004: a cross-source related filter ran as a key lookup in the
        // other database; the base query narrows to those keys with an
        // internal IN filter on its link column, qualified like every other
        // base column once a join exists. The chunked, parenthesised OR of
        // the bound keys is rendered by SelectBuilder's shared vocabulary.
        for (AggregateSpec.InFilter in : spec.internalInFilters()) {
            String linkColumn = sql.resolveColumn(entity, in.column());
            conditions.add(new SelectBuilder.FilterCondition(
                    baseAlias + sql.quote(linkColumn), "in", in.values()));
        }

        List<GroupTerm> groups = new ArrayList<>(resolved.size());
        for (ResolvedGroup plan : resolved) {
            AggregateSpec.Group group = plan.group();
            DateBucket bucket = group.bucket();
            if (plan.related()) {
                Join join = joins.get(pathKey(group.column(), plan.hops()));
                String target = plan.targetColumn().name();
                String reference = join.alias() + "." + sql.quote(target);
                groups.add(new GroupTerm(bucket == null ? reference
                                : DateBucketSql.expression(databaseType, reference, bucket),
                        group.outputName(),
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
        return new Plan(List.copyOf(groups), metrics, List.copyOf(joins.values()),
                List.copyOf(conditions), baseAlias);
    }

    /** Adds each hop in a resolved same-source path, reusing every prefix. */
    private void addJoins(EntityModel base, String firstColumn, List<ResolvedHop> hops,
                          EntityModel target, ColumnModel targetKey,
                          Map<String, Join> joins) {
        if (hops.isEmpty()) {
            String baseColumn = sql.resolveColumn(base, firstColumn);
            joins.computeIfAbsent(pathKey(firstColumn, hops), name -> new Join(
                    "j" + (joins.size() + 1), target, targetKey, baseColumn, "b"));
            return;
        }

        String parentAlias = "b";
        List<String> path = new ArrayList<>();
        for (ResolvedHop hop : hops) {
            String fromColumn = hop.fromColumn().name();
            path.add(fromColumn);
            String key = String.join("\u0000", path).toLowerCase(Locale.ROOT);
            Join join = joins.get(key);
            if (join == null) {
                join = new Join("j" + (joins.size() + 1), hop.targetEntity(),
                        hop.targetKey(), fromColumn, parentAlias);
                joins.put(key, join);
            }
            parentAlias = join.alias();
        }
    }

    private String pathKey(String firstColumn, List<ResolvedHop> hops) {
        if (hops.isEmpty()) {
            return firstColumn.toLowerCase(Locale.ROOT);
        }
        List<String> path = new ArrayList<>();
        for (ResolvedHop hop : hops) {
            path.add(hop.fromColumn().name());
        }
        return String.join("\u0000", path).toLowerCase(Locale.ROOT);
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
    private record Join(String alias, EntityModel target, ColumnModel key, String baseColumn,
                        String parentAlias) {
    }

    /** A fully resolved build: groups and metrics, the joins they need, the related-filter
     *  conditions on their aliases, and the base-column prefix. */
    private record Plan(List<GroupTerm> groups, List<ResolvedMetric> metrics, List<Join> joins,
                        List<SelectBuilder.FilterCondition> filters, String baseAlias) {

        boolean joined() {
            return !joins.isEmpty();
        }
    }

    private record ResolvedMetric(AggregateSpec.Function function, String column, String alias) {}
}
