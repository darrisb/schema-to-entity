package com.example.dynamicmeta.data;

/** One resolved relationship hop in a related group or filter chain. */
public record ResolvedHop(String fromSource, EntityModel fromEntity, ColumnModel fromColumn,
                          String targetSource, EntityModel targetEntity,
                          ColumnModel targetKey) {
}
