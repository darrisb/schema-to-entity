package com.example.dynamicmeta.data;

import java.util.List;

/**
 * One related aggregate filter ({@code operator.fk_column->target_column})
 * turned into the plan that a later step will execute.
 * <p>
 * A related filter names a column of a linked table, so its plan carries the
 * same link resolution as a {@link ResolvedGroup}: the source, entity, key
 * column and filtered column it reaches through a declared or confirmed
 * relationship, plus whether the link stays inside the base source (a joined
 * SQL predicate later) or crosses into another database (a key lookup and IN
 * filter later). The raw value is converted with the target column's type by
 * the same rules normal filters follow, exactly as {@link ResolvedGroup}
 * carries a validated resolution rather than SQL.
 *
 * @param filter       the spec filter this plan resolves
 * @param targetSource source the linked table lives in
 * @param targetEntity the linked table's model
 * @param targetKey    the target column the relationship points at (the join
 *                     key)
 * @param targetColumn the linked column being filtered, resolved to its
 *                     discovered spelling
 * @param sameSource   true when the link stays within the base source's
 *                     database; false when the filter must look keys up in
 *                     another one
 * @param value        the filter's raw value converted to the target column's
 *                     Java type: {@link java.math.BigDecimal},
 *                     {@link java.time.LocalDate}, {@link java.time.Instant}
 *                     or {@link java.time.LocalDateTime} for a timestamp,
 *                     {@link Boolean} for {@code isnull} and boolean columns,
 *                     or the raw {@link String} for text filters
 */
public record ResolvedFilter(AggregateSpec.RelatedFilter filter, String targetSource,
                             EntityModel targetEntity, ColumnModel targetKey,
                             ColumnModel targetColumn, boolean sameSource, Object value,
                             List<ResolvedHop> hops) {

    public ResolvedFilter {
        hops = hops == null ? List.of() : List.copyOf(hops);
    }

    /** Compatibility constructor for callers that construct a one-link plan. */
    public ResolvedFilter(AggregateSpec.RelatedFilter filter, String targetSource,
                          EntityModel targetEntity, ColumnModel targetKey,
                          ColumnModel targetColumn, boolean sameSource, Object value) {
        this(filter, targetSource, targetEntity, targetKey, targetColumn, sameSource, value,
                List.of());
    }

    /** The resolved key of this filter, {@code fk_column->target_column}. */
    public String key() {
        return filter.column() + "->" + targetColumn.name();
    }
}
