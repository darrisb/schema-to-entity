package com.example.dynamicmeta.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turns each related aggregate group ({@code fk_column->target_column}) into a
 * {@link ResolvedGroup} plan, and each related filter
 * ({@code operator.fk_column->target_column}) into a {@link ResolvedFilter}
 * plan: which relationship it follows, the target source, entity and column
 * models, and whether the link stays within one source.
 * <p>
 * Links come from {@link RelationshipExpander}, so only declared or confirmed
 * relationships resolve; a proposed or rejected one is refused with a message
 * pointing at the Relationships screen. Target names are resolved against the
 * cached schema case-insensitively, which makes hidden columns invisible here
 * as everywhere else, since they never enter the model. A related filter's
 * value is converted with the target column's type through
 * {@link QueryParameterParser#convertFilterValue(ColumnModel, String, String)},
 * so it follows exactly the rules normal filters do, and the failure messages
 * name the related key.
 * <p>
 * The plan is validation only — no SQL. Rules that follow from how it will
 * later run: a date bucket is allowed only on a {@code DATE} or
 * {@code TIMESTAMP} target column, truncated in SQL for a same-source link
 * and in Java by {@link DateBucketValue} for a cross-source one, and a
 * cross-source group allows only {@code count}, {@code sum}, {@code min} and
 * {@code max} metrics because an average cannot be recombined from
 * per-database parts.
 */
public final class RelatedGroupResolver {

    private final RelationshipExpander expander;
    private final SchemaCache cache;

    public RelatedGroupResolver(RelationshipExpander expander, SchemaCache cache) {
        this.expander = Objects.requireNonNull(expander, "expander");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    /**
     * Resolves every group of the spec, returning one plan per group in the
     * same order as {@code spec.groupBy()}. Plain groups pass through with null
     * target fields.
     *
     * @throws IllegalArgumentException when a link is not usable, a target
     *         column does not exist, a bucket does not fit the link or column,
     *         or a metric cannot be combined across databases
     */
    public List<ResolvedGroup> resolve(String source, EntityModel base, AggregateSpec spec) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(spec, "spec");

        List<ResolvedGroup> resolved = new ArrayList<>(spec.groupBy().size());
        boolean crossSource = false;
        for (AggregateSpec.Group group : spec.groupBy()) {
            if (group.relatedColumn() == null) {
                resolved.add(ResolvedGroup.plain(group));
                continue;
            }
            ResolvedGroup plan = resolveOne(source, base, group);
            crossSource |= !plan.sameSource();
            resolved.add(plan);
        }
        if (crossSource) {
            requireCombinableAcrossSources(spec);
        }
        return List.copyOf(resolved);
    }

    /**
     * Resolves every related filter of the spec, returning one plan per filter
     * in the same order as {@code spec.relatedFilters()}. Each filter follows
     * the same link lookup as a related group and its raw value is converted
     * with the target column's type by the normal filter rules.
     *
     * @throws IllegalArgumentException when a link is not usable, a target
     *         column does not exist, or the value cannot be converted for the
     *         target column or does not fit the operator; conversion messages
     *         name the related key, {@code fk_column->target_column}
     */
    public List<ResolvedFilter> resolveFilters(String source, EntityModel base,
                                               AggregateSpec spec) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(spec, "spec");

        List<ResolvedFilter> resolved = new ArrayList<>(spec.relatedFilters().size());
        for (AggregateSpec.RelatedFilter filter : spec.relatedFilters()) {
            ResolvedLink link = resolveLink(source, base, filter.column(), filter.via(),
                    filter.relatedColumn());
            Object value = QueryParameterParser.convertFilterValue(link.targetColumn(),
                    filter.operator(), filter.rawValue(),
                    filter.column() + "->" + String.join("->", filter.via())
                            + (filter.via().isEmpty() ? "" : "->")
                            + link.targetColumn().name());
            resolved.add(new ResolvedFilter(filter, link.targetSource(), link.targetEntity(),
                    link.targetKey(), link.targetColumn(), link.sameSource(), value, link.hops()));
        }
        return List.copyOf(resolved);
    }

    private ResolvedGroup resolveOne(String source, EntityModel base, AggregateSpec.Group group) {
        ResolvedLink link = resolveLink(source, base, group.column(), group.via(),
                group.relatedColumn());
        if (group.bucket() != null) {
            ColumnModel column = link.targetColumn();
            if (column.category() != ColumnCategory.DATE
                    && column.category() != ColumnCategory.TIMESTAMP) {
                throw new IllegalArgumentException("Date bucket needs a date or timestamp"
                        + " column; '" + column.name() + "' is " + column.category());
            }
            if (!link.sameSource() && link.hops().size() > 1) {
                throw new IllegalArgumentException(
                        "Date buckets are not supported across cross-source link chains");
            }
        }
        return new ResolvedGroup(group, link.targetSource(), link.targetEntity(),
                link.targetKey(), link.targetColumn(), link.sameSource(), link.hops());
    }

    /**
     * Follows one {@code fk_column->target_column} key through the graph: the
     * link must be declared or confirmed, and both the relationship's target
     * column and the requested one must exist in the target's cached schema.
     */
    private ResolvedLink resolveLink(String source, EntityModel base, String column,
                                     List<String> via, String relatedColumn) {
        List<ResolvedHop> hops = new ArrayList<>();
        String currentSource = source;
        EntityModel currentEntity = base;
        String currentColumn = column;
        boolean sameSource = true;
        for (int i = 0; i <= via.size(); i++) {
            RelationshipExpander.Expansion expansion;
            try {
                expansion = expander.resolve(currentSource, currentEntity.name(), currentColumn);
            } catch (IllegalArgumentException notLinked) {
                String failed = i == 0 ? currentColumn
                        : currentEntity.name() + "." + currentColumn;
                String message = "'" + failed
                        + "' has no declared or confirmed relationship; confirm one on the"
                        + " Relationships screen first";
                throw new MissingLinkException(currentSource, currentEntity.name(),
                        currentColumn, message, notLinked);
            }
            EntityModel target = cache.get(expansion.targetSource())
                    .entity(expansion.targetEntity());
            ColumnModel from = requireColumn(currentEntity, currentColumn);
            ColumnModel key = requireColumn(target, expansion.targetColumn());
            hops.add(new ResolvedHop(currentSource, currentEntity, from,
                    expansion.targetSource(), target, key));
            sameSource &= expansion.targetSource().equalsIgnoreCase(source);
            currentSource = expansion.targetSource();
            currentEntity = target;
            currentColumn = i < via.size() ? via.get(i) : relatedColumn;
        }
        ColumnModel linked = requireColumn(currentEntity, relatedColumn);
        return new ResolvedLink(currentSource, currentEntity, hops.getLast().targetKey(),
                linked, sameSource, List.copyOf(hops));
    }

    /** Where one {@code fk_column->target_column} key lands: link, models, flag. */
    private record ResolvedLink(String targetSource, EntityModel targetEntity,
                                ColumnModel targetKey, ColumnModel targetColumn,
                                boolean sameSource, List<ResolvedHop> hops) {
    }

    /** Resolves a column of the target entity to its discovered spelling. */
    private static ColumnModel requireColumn(EntityModel target, String requested) {
        for (ColumnModel column : target.columns()) {
            if (column.name().equalsIgnoreCase(requested)) {
                return column;
            }
        }
        throw new IllegalArgumentException(
                target.name() + " has no column '" + requested + "'");
    }

    /** Only count, sum, min and max can be recombined from two databases. */
    private static void requireCombinableAcrossSources(AggregateSpec spec) {
        for (AggregateSpec.Metric metric : spec.metrics()) {
            if (metric.function() == AggregateSpec.Function.AVG) {
                throw new IllegalArgumentException(
                        "avg cannot be combined across databases; use sum and count");
            }
        }
    }
}
