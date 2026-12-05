package com.example.dynamicmeta.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Parses aggregate endpoint parameters against a cached entity schema. */
public final class AggregateParameterParser {

    private static final String GROUP = "group";
    private static final String METRIC = "metric";
    private static final String SORT = "sort";
    private static final String RELATION_ARROW = "->";

    private final QueryParameterParser filterParser;

    public AggregateParameterParser(QueryParameterParser filterParser) {
        this.filterParser = Objects.requireNonNull(filterParser, "filterParser");
    }

    public AggregateSpec parse(EntityModel entity, Map<String, List<String>> parameters) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(parameters, "parameters");

        Map<String, List<String>> filters = new LinkedHashMap<>(parameters);
        List<String> groups = splitCsv(filters.remove(GROUP));
        List<String> metricTokens = splitCsv(filters.remove(METRIC));
        String sortToken = optionalSingle(SORT, filters.remove(SORT));

        QuerySpec query = filterParser.parse(entity, filters);
        if (!query.fields().isEmpty() || query.offset() != null || !query.sorts().isEmpty()) {
            throw new IllegalArgumentException("Aggregate queries do not support fields or offset");
        }

        List<AggregateSpec.Group> resolvedGroups = groups.stream()
                .map(group -> parseGroup(entity, group)).toList();
        List<AggregateSpec.Metric> metrics = new ArrayList<>(metricTokens.size());
        for (String token : metricTokens) {
            metrics.add(parseMetric(entity, token));
        }

        return new AggregateSpec(resolvedGroups, metrics, query.equals(), query.notEquals(),
                query.contains(), query.nullChecks(), query.ranges(),
                parseSort(sortToken, resolvedGroups, metrics), query.limit());
    }

    /**
     * Parses one group token: {@code column}, {@code column:bucket}, or a
     * related group {@code column->relatedColumn[:bucket]} that groups by a
     * column of a linked table. For a related group only the base column is
     * checked against the entity; the related column and the bucket's fit are
     * validated later against the target table, which lives in another
     * entity.
     */
    private static AggregateSpec.Group parseGroup(EntityModel entity, String token) {
        int arrow = token.indexOf(RELATION_ARROW);
        if (arrow < 0) {
            return parsePlainGroup(entity, token);
        }
        return parseRelatedGroup(entity, token, arrow);
    }

    /** A group over the entity's own column, optionally date-bucketed. */
    private static AggregateSpec.Group parsePlainGroup(EntityModel entity, String token) {
        int colon = token.indexOf(':');
        if (colon < 0) {
            return new AggregateSpec.Group(resolveColumn(entity, token).name(), null);
        }
        String column = token.substring(0, colon);
        String bucket = token.substring(colon + 1);
        if (column.isBlank() || bucket.isBlank()) {
            throw new IllegalArgumentException("Invalid group '" + token + "'");
        }
        DateBucket dateBucket = DateBucket.parse(bucket);
        ColumnModel resolved = resolveColumn(entity, column);
        if (resolved.category() != ColumnCategory.DATE
                && resolved.category() != ColumnCategory.TIMESTAMP) {
            throw new IllegalArgumentException("Date bucket needs a date or timestamp column; '"
                    + resolved.name() + "' is " + resolved.category());
        }
        return new AggregateSpec.Group(resolved.name(), dateBucket);
    }

    /**
     * Splits a {@code column->relatedColumn[:bucket]} token. The arrow is the
     * first separator, so the base column may not carry a bucket of its own;
     * the bucket applies to the related column. Names with whitespace or
     * empty parts are rejected.
     */
    private static AggregateSpec.Group parseRelatedGroup(EntityModel entity, String token,
                                                         int arrow) {
        if (token.indexOf(RELATION_ARROW, arrow + RELATION_ARROW.length()) >= 0) {
            throw new IllegalArgumentException("Invalid group '" + token
                    + "': at most one '->' is allowed");
        }
        String column = token.substring(0, arrow);
        String rest = token.substring(arrow + RELATION_ARROW.length());
        int colon = rest.indexOf(':');
        String relatedColumn = colon < 0 ? rest : rest.substring(0, colon);
        String bucket = colon < 0 ? null : rest.substring(colon + 1);
        if (column.isEmpty() || hasWhitespace(column) || column.indexOf(':') >= 0
                || relatedColumn.isEmpty() || hasWhitespace(relatedColumn)
                || (bucket != null && bucket.isBlank())) {
            throw new IllegalArgumentException("Invalid group '" + token + "'");
        }
        DateBucket dateBucket = bucket == null ? null : DateBucket.parse(bucket);
        return new AggregateSpec.Group(resolveColumn(entity, column).name(),
                relatedColumn, dateBucket);
    }

    private static boolean hasWhitespace(String value) {
        return value.chars().anyMatch(Character::isWhitespace);
    }

    private static AggregateSpec.Metric parseMetric(EntityModel entity, String token) {
        String[] parts = token.split(":", -1);
        AggregateSpec.Function function;
        try {
            function = AggregateSpec.Function.valueOf(parts[0].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid metric '" + token + "'");
        }
        if (function == AggregateSpec.Function.COUNT && parts.length == 1) {
            return new AggregateSpec.Metric(function, null);
        }
        if (parts.length != 2 || parts[1].isBlank()) {
            throw new IllegalArgumentException("Invalid metric '" + token + "'");
        }
        return new AggregateSpec.Metric(function, resolveColumn(entity, parts[1]).name());
    }

    /**
     * Parses one sort token: a leading {@code -} means descending and
     * {@code +} or no prefix means ascending; a trailing {@code .asc} or
     * {@code .desc} (any case) states the direction the same way, so
     * {@code created_at_month.desc} sorts by the bucket output name
     * {@code created_at_month} descending. A token that exactly names a
     * selected group or metric is kept whole, so a column like
     * {@code release.desc} stays sortable by its full name.
     */
    private static AggregateSpec.Sort parseSort(String token, List<AggregateSpec.Group> groups,
                                                List<AggregateSpec.Metric> metrics) {
        if (token == null) return null;
        String column = token;
        QuerySpec.Direction direction = QuerySpec.Direction.ASC;
        if (token.startsWith("-")) {
            direction = QuerySpec.Direction.DESC;
            column = token.substring(1);
        } else if (token.startsWith("+")) {
            column = token.substring(1);
        } else if (!isSelectedName(column, groups, metrics)) {
            String lowered = column.toLowerCase(Locale.ROOT);
            if (lowered.endsWith(".desc")) {
                direction = QuerySpec.Direction.DESC;
                column = column.substring(0, column.length() - ".desc".length());
            } else if (lowered.endsWith(".asc")) {
                column = column.substring(0, column.length() - ".asc".length());
            }
        }
        if (column.isBlank()) {
            throw new IllegalArgumentException("Invalid aggregate sort");
        }
        return new AggregateSpec.Sort(column, direction);
    }

    /** True when the token names a selected group or metric exactly, ignoring case. */
    private static boolean isSelectedName(String name, List<AggregateSpec.Group> groups,
                                          List<AggregateSpec.Metric> metrics) {
        for (AggregateSpec.Group group : groups) {
            if (group.outputName().equalsIgnoreCase(name)) return true;
        }
        for (AggregateSpec.Metric metric : metrics) {
            if (metricAlias(metric).equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    /** The alias AggregateBuilder gives a metric: {@code count} or {@code <function>_<column>}. */
    private static String metricAlias(AggregateSpec.Metric metric) {
        if (metric.column() == null) return "count";
        return metric.function().name().toLowerCase(Locale.ROOT) + "_"
                + metric.column().toLowerCase(Locale.ROOT);
    }

    private static ColumnModel resolveColumn(EntityModel entity, String requested) {
        for (ColumnModel column : entity.columns()) {
            if (column.name().equalsIgnoreCase(requested)) return column;
        }
        throw new IllegalArgumentException(
                "Unknown column '" + requested + "' for entity '" + entity.name() + "'");
    }

    private static List<String> splitCsv(List<String> values) {
        if (values == null) return List.of();
        List<String> tokens = new ArrayList<>();
        for (String value : values) {
            if (value == null) continue;
            for (String token : value.split(",")) {
                if (!token.trim().isEmpty()) tokens.add(token.trim());
            }
        }
        return tokens;
    }

    private static String optionalSingle(String name, List<String> values) {
        if (values == null) return null;
        if (values.size() != 1 || values.getFirst() == null) {
            throw new IllegalArgumentException(
                    "Query parameter '" + name + "' may be given only once");
        }
        return values.getFirst().trim();
    }
}
