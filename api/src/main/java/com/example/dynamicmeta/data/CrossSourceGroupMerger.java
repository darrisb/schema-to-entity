package com.example.dynamicmeta.data;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * RG-004 step 3: finishes a cross-source related-group aggregate in Java.
 * <p>
 * {@link DataQueryService} has already run the same aggregate grouped by the
 * link column (step 1) and looked up the target values for those keys in the
 * other database (step 2) — a date-bucketed group arrives already truncated
 * to the bucket's first day, computed by {@link DateBucketValue} because the
 * bucket cannot run as SQL in the base database. This class replaces each
 * link value by its target
 * value — {@code null} when no target row matched, so unmatched keys land in
 * one null group together — then merges the rows whose group values are now
 * equal: {@code count} and {@code sum} add, {@code min} keeps the smallest
 * and {@code max} the largest, and {@code null + x = x}. The link column
 * itself disappears; its group reappears under the spec output name
 * ({@code department_id_name} style).
 * <p>
 * Sort and limit are applied here too, because the merged rows no longer
 * exist in any single database. A requested sort names any output name
 * (group or metric), case-insensitively, exactly like
 * {@link AggregateBuilder}; with none, the default order follows the SQL
 * default: a bucketed group chronologically, else the {@code count} metric
 * or the first metric descending. Null group values sort last ascending,
 * like the SQL default on PostgreSQL and SQL Server.
 * <p>
 * Pure: no JDBC, no connections. Link values are matched to target keys by
 * value across numeric types through {@link DataQueryService#matchKey}.
 */
public final class CrossSourceGroupMerger {

    /**
     * One cross-source group: the step-1 row key it replaces (the link
     * column), the output name it takes in the merged rows, and the target
     * values found in the other database keyed by
     * {@link DataQueryService#matchKey} of the target key value.
     */
    public record Replacement(String linkColumn, String outputName, ColumnModel targetKey,
                              Map<Object, Object> targetValues) {

        public Replacement {
            linkColumn = Objects.requireNonNull(linkColumn, "linkColumn");
            outputName = Objects.requireNonNull(outputName, "outputName");
            targetKey = Objects.requireNonNull(targetKey, "targetKey");
            targetValues = Collections.unmodifiableMap(new LinkedHashMap<>(targetValues));
        }
    }

    /** Final key of one group, and whether it is date-bucketed (chronological default). */
    public record GroupOutput(String name, boolean chronological) {
        public GroupOutput {
            name = Objects.requireNonNull(name, "name");
        }
    }

    /** One metric's output alias and the function that produced it. */
    public record MetricOutput(String alias, AggregateSpec.Function function) {
        public MetricOutput {
            alias = Objects.requireNonNull(alias, "alias");
            function = Objects.requireNonNull(function, "function");
        }
    }

    private CrossSourceGroupMerger() {
    }

    /**
     * Replaces, merges, sorts and limits the step-1 rows.
     *
     * @param rows         base-database rows keyed by the step-1 group names
     *                     (plain groups and link columns) and metric aliases
     * @param groups       the spec's final group output names, in spec order
     * @param replacements one entry per cross-source group
     * @param metrics      the metric aliases with their functions
     * @param sort         the requested sort by any output name, or null
     * @param limit        the requested row limit, or null for all merged rows
     * @return merged rows keyed by the final output names; the link columns
     *         are not in them
     * @throws IllegalArgumentException when a requested sort names neither a
     *         group nor a metric, or an avg needs combining across databases
     */
    public static List<Map<String, Object>> merge(List<Map<String, Object>> rows,
                                                  List<GroupOutput> groups,
                                                  List<Replacement> replacements,
                                                  List<MetricOutput> metrics,
                                                  AggregateSpec.Sort sort,
                                                  Integer limit) {
        Objects.requireNonNull(rows, "rows");
        Objects.requireNonNull(groups, "groups");
        Objects.requireNonNull(replacements, "replacements");
        Objects.requireNonNull(metrics, "metrics");

        Map<List<Object>, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> replaced = replaceLinks(row, groups, replacements);
            List<Object> identity = new ArrayList<>(groups.size());
            for (GroupOutput group : groups) {
                identity.add(value(replaced, group.name()));
            }
            Map<String, Object> kept = merged.putIfAbsent(identity, replaced);
            if (kept != null) {
                combine(kept, replaced, metrics);
            }
        }
        List<Map<String, Object>> result = new ArrayList<>(merged.values());
        SortOrder order = resolveSort(groups, metrics, sort);
        if (order != null) {
            result.sort(order.comparator());
        }
        if (limit != null && result.size() > limit) {
            return List.copyOf(result.subList(0, limit));
        }
        return List.copyOf(result);
    }

    /**
     * Rewrites one row: every link column value is looked up in its target
     * map and the pair is re-keyed to the group's output name. Two groups
     * over the same link column both reappear, which is why all matching
     * replacements are applied to the one value the row carries.
     */
    private static Map<String, Object> replaceLinks(Map<String, Object> row,
                                                    List<GroupOutput> groups,
                                                    List<Replacement> replacements) {
        Map<String, Object> replaced = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            List<Replacement> links = replacementsFor(entry.getKey(), replacements);
            if (links.isEmpty()) {
                replaced.put(entry.getKey(), entry.getValue());
                continue;
            }
            for (Replacement link : links) {
                replaced.put(link.outputName(), targetValue(entry.getValue(), link));
            }
        }
        // A requested plain group on the link column and a cross-source group
        // over it collapse into one base row key, so the plain name can go
        // missing; that combination is degenerate and left unmerged.
        for (GroupOutput group : groups) {
            replaced.putIfAbsent(group.name(), null);
        }
        return replaced;
    }

    private static Object targetValue(Object linkValue, Replacement replacement) {
        if (linkValue == null) {
            return null;
        }
        return replacement.targetValues().get(
                DataQueryService.matchKey(linkValue, replacement.targetKey()));
    }

    private static List<Replacement> replacementsFor(String key,
                                                     List<Replacement> replacements) {
        List<Replacement> matching = new ArrayList<>(1);
        for (Replacement replacement : replacements) {
            if (replacement.linkColumn().equalsIgnoreCase(key)) {
                matching.add(replacement);
            }
        }
        return matching;
    }

    /** Adds one merged row into the row kept for its group. */
    private static void combine(Map<String, Object> kept, Map<String, Object> row,
                                List<MetricOutput> metrics) {
        for (MetricOutput metric : metrics) {
            Object current = value(kept, metric.alias());
            Object added = value(row, metric.alias());
            kept.put(metric.alias(), switch (metric.function()) {
                case COUNT, SUM -> add(current, added);
                case MIN -> extreme(current, added, true);
                case MAX -> extreme(current, added, false);
                case AVG -> throw new IllegalArgumentException(
                        "avg cannot be combined across databases; use sum and count");
            });
        }
    }

    /** Sums two numbers, keeping whole numbers whole; null + x = x. */
    private static Object add(Object a, Object b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        BigDecimal left = decimal(a);
        BigDecimal right = decimal(b);
        if (left == null || right == null) {
            return a;
        }
        BigDecimal sum = left.add(right);
        if (isIntegral(a) && isIntegral(b)) {
            try {
                return sum.longValueExact();
            } catch (ArithmeticException tooLarge) {
                return sum.toBigInteger();
            }
        }
        return sum;
    }

    /** Keeps the smaller (min) or larger (max) value; null + x = x. */
    private static Object extreme(Object a, Object b, boolean smallest) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        int compared = compareValues(a, b);
        return (smallest ? compared <= 0 : compared >= 0) ? a : b;
    }

    /** Sorts by any output name; mirrors the SQL default order when none was asked for. */
    private record SortOrder(String name, boolean descending) {

        Comparator<Map<String, Object>> comparator() {
            Comparator<Object> values = CrossSourceGroupMerger::compareValues;
            if (descending) {
                values = values.reversed();
            }
            Comparator<Object> direction = values;
            return Comparator.comparing(row -> value(row, name), direction);
        }
    }

    private static SortOrder resolveSort(List<GroupOutput> groups, List<MetricOutput> metrics,
                                         AggregateSpec.Sort sort) {
        if (sort != null) {
            String group = firstMatching(groups, sort.column());
            if (group != null) {
                return new SortOrder(group,
                        sort.effectiveDirection() == QuerySpec.Direction.DESC);
            }
            String metric = firstMetric(metrics, sort.column());
            if (metric != null) {
                return new SortOrder(metric,
                        sort.effectiveDirection() == QuerySpec.Direction.DESC);
            }
            throw new IllegalArgumentException(
                    "Unknown aggregate sort column '" + sort.column() + "'");
        }
        String chronological = groups.stream()
                .filter(GroupOutput::chronological)
                .map(GroupOutput::name)
                .findFirst().orElse(null);
        if (chronological != null) {
            return new SortOrder(chronological, false);
        }
        String count = firstMetric(metrics, "count");
        if (count != null) {
            return new SortOrder(count, true);
        }
        if (!metrics.isEmpty()) {
            return new SortOrder(metrics.getFirst().alias(), true);
        }
        if (!groups.isEmpty()) {
            return new SortOrder(groups.getFirst().name(), false);
        }
        return null;
    }

    private static String firstMatching(List<GroupOutput> groups, String name) {
        for (GroupOutput group : groups) {
            if (group.name().equalsIgnoreCase(name)) {
                return group.name();
            }
        }
        return null;
    }

    private static String firstMetric(List<MetricOutput> metrics, String name) {
        for (MetricOutput metric : metrics) {
            if (metric.alias().equalsIgnoreCase(name)) {
                return metric.alias();
            }
        }
        return null;
    }

    /**
     * Orders two values: numbers by value (so a Long and a BigDecimal of the
     * same number tie), other values as text (ISO dates sort chronologically).
     * Nulls sort last ascending, which a reversed comparator turns into first
     * descending, the same way PostgreSQL orders an unqualified sort.
     */
    private static int compareValues(Object a, Object b) {
        if (a == null || b == null) {
            if (a == b) {
                return 0;
            }
            return a == null ? 1 : -1;
        }
        BigDecimal left = decimal(a);
        BigDecimal right = decimal(b);
        if (left != null && right != null) {
            return left.compareTo(right);
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof BigInteger bigInteger) {
            return new BigDecimal(bigInteger);
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        if (value instanceof String text && text.matches("-?\\d+(\\.\\d+)?")) {
            return new BigDecimal(text);
        }
        return null;
    }

    private static boolean isIntegral(Object value) {
        return value instanceof Long || value instanceof Integer
                || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger;
    }

    /** Reads a row value ignoring the key's case, as everywhere in this package. */
    private static Object value(Map<String, Object> row, String key) {
        Object exact = row.get(key);
        if (exact != null || row.containsKey(key)) {
            return exact;
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
