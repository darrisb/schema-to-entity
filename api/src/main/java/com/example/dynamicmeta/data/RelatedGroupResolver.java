package com.example.dynamicmeta.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turns each related aggregate group ({@code fk_column->target_column}) into a
 * {@link ResolvedGroup} plan: which relationship it follows, the target source,
 * entity and column models, and whether the link stays within one source.
 * <p>
 * Links come from {@link RelationshipExpander}, so only declared or confirmed
 * relationships resolve; a proposed or rejected one is refused with a message
 * pointing at the Relationships screen. Target names are resolved against the
 * cached schema case-insensitively, which makes hidden columns invisible here
 * as everywhere else, since they never enter the model.
 * <p>
 * The plan is validation only — no SQL. Rules that follow from how it will
 * later run: a date bucket is allowed only on a {@code DATE} or
 * {@code TIMESTAMP} target column of a same-source link (cross-source buckets
 * would need the bucket computed in a second database), and a cross-source
 * group allows only {@code count}, {@code sum}, {@code min} and {@code max}
 * metrics because an average cannot be recombined from per-database parts.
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
                resolved.add(new ResolvedGroup(group, null, null, null, null, false));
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

    private ResolvedGroup resolveOne(String source, EntityModel base, AggregateSpec.Group group) {
        RelationshipExpander.Expansion expansion;
        try {
            expansion = expander.resolve(source, base.name(), group.column());
        } catch (IllegalArgumentException notLinked) {
            throw new IllegalArgumentException("'" + group.column()
                    + "' has no declared or confirmed relationship; confirm one on the"
                    + " Relationships screen first", notLinked);
        }
        EntityModel target = cache.get(expansion.targetSource())
                .entity(expansion.targetEntity());
        ColumnModel key = requireColumn(target, expansion.targetColumn());
        ColumnModel column = requireColumn(target, group.relatedColumn());
        boolean sameSource = expansion.targetSource().equalsIgnoreCase(source);
        if (group.bucket() != null) {
            if (!sameSource) {
                throw new IllegalArgumentException(
                        "date buckets on a column in another database are not supported");
            }
            if (column.category() != ColumnCategory.DATE
                    && column.category() != ColumnCategory.TIMESTAMP) {
                throw new IllegalArgumentException("Date bucket needs a date or timestamp"
                        + " column; '" + column.name() + "' is " + column.category());
            }
        }
        return new ResolvedGroup(group, expansion.targetSource(), target, key, column,
                sameSource);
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
