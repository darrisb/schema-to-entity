package com.example.dynamicmeta.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Immutable description of one read-only grouped aggregate query. */
public record AggregateSpec(
        List<Group> groupBy,
        List<Metric> metrics,
        Map<String, Object> equals,
        Map<String, Object> notEquals,
        Map<String, String> contains,
        Map<String, Boolean> nullChecks,
        List<QuerySpec.RangeFilter> ranges,
        Sort sort,
        Integer limit,
        List<RelatedFilter> relatedFilters,
        List<InFilter> internalInFilters) {

    public AggregateSpec {
        groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        equals = copyOf(equals);
        notEquals = copyOf(notEquals);
        contains = copyOf(contains);
        nullChecks = copyOf(nullChecks);
        ranges = ranges == null ? List.of() : List.copyOf(ranges);
        relatedFilters = relatedFilters == null ? List.of() : List.copyOf(relatedFilters);
        internalInFilters = internalInFilters == null ? List.of()
                : List.copyOf(internalInFilters);
        if (groupBy.size() > 3) {
            throw new IllegalArgumentException("At most 3 group columns are allowed");
        }
        if (metrics.isEmpty()) {
            throw new IllegalArgumentException("At least one metric is required");
        }
        if (limit != null && (limit < 1 || limit > 500)) {
            throw new IllegalArgumentException("Aggregate limit must be between 1 and 500");
        }
    }

    /** A spec without internal IN filters: every call site's view before RF-004. */
    public AggregateSpec(List<Group> groupBy, List<Metric> metrics, Map<String, Object> equals,
                         Map<String, Object> notEquals, Map<String, String> contains,
                         Map<String, Boolean> nullChecks, List<QuerySpec.RangeFilter> ranges,
                         Sort sort, Integer limit, List<RelatedFilter> relatedFilters) {
        this(groupBy, metrics, equals, notEquals, contains, nullChecks, ranges, sort, limit,
                relatedFilters, List.of());
    }

    /** A spec whose filters all read the base entity: {@code relatedFilters} is empty. */
    public AggregateSpec(List<Group> groupBy, List<Metric> metrics, Map<String, Object> equals,
                         Map<String, Object> notEquals, Map<String, String> contains,
                         Map<String, Boolean> nullChecks, List<QuerySpec.RangeFilter> ranges,
                         Sort sort, Integer limit) {
        this(groupBy, metrics, equals, notEquals, contains, nullChecks, ranges, sort, limit,
                List.of());
    }

    /**
     * The same spec plus the internal IN filters (RF-004) a cross-database
     * related filter turned into after its target keys were looked up. Only
     * {@link DataQueryService} hands these along; the parameter parser never
     * produces one, so no request can carry an IN filter.
     */
    public AggregateSpec withInternalInFilters(List<InFilter> inFilters) {
        return new AggregateSpec(groupBy, metrics, equals, notEquals, contains, nullChecks,
                ranges, sort, limit, relatedFilters, inFilters);
    }

    /**
     * One grouping target: a schema-resolved column of the base entity with
     * an optional date bucket, plus an optional {@code relatedColumn} naming
     * a column of a linked table reached through that column (for example
     * {@code department_id->name}). A null {@code bucket} means group by the
     * plain column; a null {@code relatedColumn} means the group reads the
     * base entity's own column.
     */
    public record Group(String column, List<String> via, String relatedColumn, DateBucket bucket) {

        public Group {
            column = Objects.requireNonNull(column, "group column");
            via = via == null ? List.of() : List.copyOf(via);
        }

        /** A one-link related group, retained for existing callers. */
        public Group(String column, String relatedColumn, DateBucket bucket) {
            this(column, List.of(), relatedColumn, bucket);
        }

        /** A group over the base entity's own column. */
        public Group(String column, DateBucket bucket) {
            this(column, List.of(), null, bucket);
        }

        /**
         * Name this group contributes to the result: the column, plus the
         * lower-cased related column for a linked-table group, plus
         * {@code _bucket} with the bucket in lower case when one was
         * requested (for example {@code department_id_name} or
         * {@code order_id_order_date_month}).
         */
        public String outputName() {
            StringBuilder name = new StringBuilder(column);
            for (String linkColumn : via) {
                name.append('_').append(linkColumn.toLowerCase(Locale.ROOT));
            }
            if (relatedColumn != null) {
                name.append('_').append(relatedColumn.toLowerCase(Locale.ROOT));
            }
            if (bucket != null) {
                name.append('_').append(bucket.name().toLowerCase(Locale.ROOT));
            }
            return name.toString();
        }
    }

    /**
     * A filter naming a column of a linked table, keyed as
     * {@code operator.fk_column->target_column}, exactly as it was parsed:
     * {@code operator} is the lower-cased filter operator, {@code column} the
     * base entity's discovered spelling of the link column, {@code relatedColumn}
     * the target column as the caller wrote it — checked against the target
     * table when the link is resolved — and {@code rawValue} the value before
     * any conversion.
     */
    public record RelatedFilter(String operator, String column, List<String> via,
                                String relatedColumn, String rawValue) {
        public RelatedFilter {
            operator = Objects.requireNonNull(operator, "filter operator");
            column = Objects.requireNonNull(column, "filter column");
            relatedColumn = Objects.requireNonNull(relatedColumn, "related filter column");
            via = via == null ? List.of() : List.copyOf(via);
        }

        /** A one-link related filter, retained for existing callers. */
        public RelatedFilter(String operator, String column, String relatedColumn,
                             String rawValue) {
            this(operator, column, List.of(), relatedColumn, rawValue);
        }
    }

    /**
     * An internal IN filter (RF-004) on one base-entity column: {@code column}
     * is the link column of a cross-database related filter, {@code values} the
     * matching target keys to bind against it. Only {@link DataQueryService}
     * builds one, from the keys its lookup found — the parameter parser never
     * produces it and no request key expresses it — so an aggregate statement
     * carries these values without ever taking an IN filter from a caller. An
     * empty key list is rejected: a lookup that matched nothing short-circuits
     * before the base query, which must never render {@code IN ()}.
     */
    public record InFilter(String column, List<Object> values) {
        public InFilter {
            column = Objects.requireNonNull(column, "in filter column");
            if (values == null || values.isEmpty()) {
                throw new IllegalArgumentException("IN filter values must not be empty");
            }
            values = List.copyOf(values);
        }
    }

    public record Metric(Function function, String column) {
        public Metric {
            function = Objects.requireNonNull(function, "metric function");
            if (function != Function.COUNT && (column == null || column.isBlank())) {
                throw new IllegalArgumentException(function.name().toLowerCase()
                        + " requires a column");
            }
        }
    }

    public record Sort(String column, QuerySpec.Direction direction) {
        public Sort {
            column = Objects.requireNonNull(column, "sort column");
        }

        public QuerySpec.Direction effectiveDirection() {
            return direction == null ? QuerySpec.Direction.ASC : direction;
        }
    }

    public enum Function { COUNT, SUM, AVG, MIN, MAX }

    private static <V> Map<String, V> copyOf(Map<String, V> source) {
        if (source == null || source.isEmpty()) return Map.of();
        Map<String, V> copy = new LinkedHashMap<>();
        source.forEach((key, value) -> copy.put(
                Objects.requireNonNull(key, "column name"),
                Objects.requireNonNull(value, "filter value")));
        return Collections.unmodifiableMap(copy);
    }
}
