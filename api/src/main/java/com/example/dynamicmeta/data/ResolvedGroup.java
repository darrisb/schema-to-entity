package com.example.dynamicmeta.data;

import java.util.List;

/**
 * One aggregate group turned into the plan that a later step will execute.
 * <p>
 * A plain group of the base entity's own column carries null target fields.
 * A related group ({@code fk_column->target_column}) carries the source,
 * entity, key column and grouped column it reaches through a declared or
 * confirmed relationship, plus whether the link stays inside the base source
 * (a SQL join later) or crosses into another database (a two-step read
 * later). No SQL is produced here; the plan is a validated resolution.
 *
 * @param group        the spec group this plan resolves
 * @param targetSource source the linked table lives in, null for plain groups
 * @param targetEntity the linked table's model, null for plain groups
 * @param targetKey    the target column the relationship points at (the join
 *                     key), null for plain groups
 * @param targetColumn the linked column being grouped by, resolved to its
 *                     discovered spelling, null for plain groups
 * @param sameSource   true when the link stays within the base source's
 *                     database; false for plain groups, which follow no link
 */
public record ResolvedGroup(AggregateSpec.Group group, String targetSource,
                            EntityModel targetEntity, ColumnModel targetKey,
                            ColumnModel targetColumn, boolean sameSource,
                            List<ResolvedHop> hops) {

    public ResolvedGroup {
        hops = hops == null ? List.of() : List.copyOf(hops);
    }

    /** Compatibility constructor for callers that construct a one-link plan. */
    public ResolvedGroup(AggregateSpec.Group group, String targetSource,
                         EntityModel targetEntity, ColumnModel targetKey,
                         ColumnModel targetColumn, boolean sameSource) {
        this(group, targetSource, targetEntity, targetKey, targetColumn, sameSource, List.of());
    }

    /** A pass-through plan for a group that reads the base entity's own column. */
    public static ResolvedGroup plain(AggregateSpec.Group group) {
        return new ResolvedGroup(group, null, null, null, null, false, List.of());
    }

    /** True when this group reads a column of a linked table. */
    public boolean related() {
        return group.relatedColumn() != null;
    }
}
