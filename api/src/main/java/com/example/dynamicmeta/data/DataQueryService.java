package com.example.dynamicmeta.data;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.connection.DatabaseType;

/**
 * Executes the read-only queries behind the data API.
 * <p>
 * Every query is built by {@link SelectBuilder} from the cached schema and a
 * validated {@link QuerySpec}; values are always bind parameters. Connections
 * are taken from the {@link SourceRegistry}, and every statement is given the
 * configured query timeout and row limit. Rows are returned as ordered maps
 * with numbers kept as numbers, dates and timestamps rendered as ISO-8601
 * strings and binary columns returned as {@code null}. Whole numbers outside
 * JavaScript's safe integer range are returned as strings so browsers do not
 * round them, and timestamps without a time zone stay local date-times.
 * <p>
 * The service only ever issues {@code SELECT} and {@code SELECT COUNT(*)}
 * statements; it never generates INSERT, UPDATE, DELETE or DDL.
 */
public final class DataQueryService {

    private final SourceRegistry registry;
    private final SchemaCache schemaCache;
    private final QueryParameterParser queryParameterParser;
    private final AggregateParameterParser aggregateParameterParser;
    private final Duration queryTimeout;
    private final boolean graphEnabled;
    private final Supplier<RelationshipExpander> relationshipExpander;
    private final Supplier<RelatedGroupResolver> relatedGroupResolver;

    public DataQueryService(SourceRegistry registry,
                            SchemaCache schemaCache,
                            QueryParameterParser queryParameterParser,
                            SchemaToEntityProperties properties) {
        this(registry, schemaCache, queryParameterParser, properties, () -> null);
    }

    public DataQueryService(SourceRegistry registry, SchemaCache schemaCache,
                            QueryParameterParser queryParameterParser,
                            SchemaToEntityProperties properties,
                            Supplier<RelationshipExpander> relationshipExpander) {
        this(registry, schemaCache, queryParameterParser, properties, relationshipExpander,
                () -> null);
    }

    public DataQueryService(SourceRegistry registry, SchemaCache schemaCache,
                            QueryParameterParser queryParameterParser,
                            SchemaToEntityProperties properties,
                            Supplier<RelationshipExpander> relationshipExpander,
                            Supplier<RelatedGroupResolver> relatedGroupResolver) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.schemaCache = Objects.requireNonNull(schemaCache, "schemaCache");
        this.queryParameterParser = Objects.requireNonNull(queryParameterParser,
                "queryParameterParser");
        this.aggregateParameterParser = new AggregateParameterParser(queryParameterParser);
        Objects.requireNonNull(properties, "properties");
        Duration configured = properties.getQueryTimeout();
        this.queryTimeout = configured == null ? Duration.ZERO : configured;
        this.graphEnabled = properties.isGraphEnabled();
        this.relationshipExpander = Objects.requireNonNull(relationshipExpander,
                "relationshipExpander");
        this.relatedGroupResolver = Objects.requireNonNull(relatedGroupResolver,
                "relatedGroupResolver");
    }

    /**
     * Lists the entities discovered for a source. Each descriptor carries the
     * schema version (DR-008) it was read from, so the historical bare-array
     * response shape stays intact and clients only see one added field.
     *
     * @throws SourceNotFoundException when the source is not configured
     */
    public List<EntityDescriptor> entities(String source) {
        SourceSchema schema = schemaCache.get(source);
        String schemaVersion = schemaCache.schemaVersion(source);
        List<EntityDescriptor> entities = new ArrayList<>(schema.entities().size());
        for (EntityModel entity : schema.entities().values()) {
            List<ColumnDescriptor> columns = new ArrayList<>(entity.columns().size());
            for (ColumnModel column : entity.columns()) {
                columns.add(new ColumnDescriptor(
                        column.name(),
                        column.type(),
                        column.category().name(),
                        column.nullable()));
            }
            entities.add(new EntityDescriptor(
                    entity.name(),
                    entity.kind(),
                    entity.keyColumns(),
                    columns,
                    schemaVersion));
        }
        return List.copyOf(entities);
    }

    /**
     * The short version of the source's currently cached schema (DR-008): the
     * leading characters of the snapshot fingerprint, stable while the cache
     * serves one schema and changed by {@code refresh} or an expired TTL.
     *
     * @throws SourceNotFoundException when the source is not configured
     */
    public String schemaVersion(String source) {
        return schemaCache.schemaVersion(source);
    }

    /**
     * Runs a validated page query for one entity.
     *
     * @param includeTotal when false the COUNT statement is skipped and the
     *                     returned total is null
     * @throws SourceNotFoundException when the source is not configured
     * @throws EntityNotFoundException when the entity was not discovered
     * @throws SQLException            when the database read fails
     */
    public DataPage query(String source, String entity,
                          Map<String, List<String>> parameters,
                          boolean includeTotal) throws SQLException {
        return query(source, entity, parameters, includeTotal, List.of());
    }

    public DataPage query(String source, String entity,
                          Map<String, List<String>> parameters,
                          boolean includeTotal, List<String> expandColumns) throws SQLException {
        List<String> expansions = validateExpansions(expandColumns);
        if (!expansions.isEmpty() && !graphEnabled) {
            throw new IllegalArgumentException("expand requires graph-enabled=true");
        }
        SourceSchema schema = schemaCache.get(source);
        EntityModel model = schema.entity(entity);
        QuerySpec query = queryParameterParser.parse(model, parameters);
        for (String expansion : expansions) {
            resolveColumn(model, expansion);
        }
        QuerySpec databaseQuery = withExpansionFields(query, model, expansions);
        SelectBuilder builder = builder(schema);
        SqlStatement select = builder.select(model, databaseQuery);
        SqlStatement count = includeTotal ? builder.buildCount(model, query) : null;

        Long total;
        List<Map<String, Object>> items;
        try (Connection connection = registry.get(source).getConnection()) {
            total = count == null ? null : executeCount(connection, count, query.limit());
            items = executeRows(connection, select, query.limit());
        }
        if (!expansions.isEmpty()) {
            items = expand(source, model, items, expansions);
            items = removeInternalFields(items, query.fields(), model, expansions);
        }
        return new DataPage(items, total, query.limit(), query.offset());
    }

    private static QuerySpec withExpansionFields(QuerySpec query, EntityModel model,
                                                  List<String> expansions) {
        if (query.fields().isEmpty() || expansions.isEmpty()) {
            return query;
        }
        List<String> fields = new ArrayList<>(query.fields());
        for (String expansion : expansions) {
            String actual = resolveColumn(model, expansion).name();
            if (fields.stream().noneMatch(field -> field.equalsIgnoreCase(actual))) {
                fields.add(actual);
            }
        }
        return new QuerySpec(fields, query.equals(), query.notEquals(), query.contains(),
                query.nullChecks(), query.ranges(), query.sorts(), query.limit(), query.offset());
    }

    private static List<Map<String, Object>> removeInternalFields(
            List<Map<String, Object>> rows, List<String> requestedFields,
            EntityModel model, List<String> expansions) {
        if (requestedFields.isEmpty()) {
            return rows;
        }
        Set<String> requested = new java.util.HashSet<>();
        requestedFields.forEach(field -> requested.add(field.toLowerCase(java.util.Locale.ROOT)));
        for (Map<String, Object> row : rows) {
            for (String expansion : expansions) {
                String actual = resolveColumn(model, expansion).name();
                if (!requested.contains(actual.toLowerCase(java.util.Locale.ROOT))) {
                    row.keySet().removeIf(key -> key.equalsIgnoreCase(actual));
                }
            }
        }
        return rows;
    }

    private List<Map<String, Object>> expand(String source, EntityModel model,
                                              List<Map<String, Object>> rows,
                                              List<String> columns) throws SQLException {
        RelationshipExpander expander = relationshipExpander.get();
        if (expander == null) {
            throw new IllegalArgumentException("expand requires graph-enabled=true");
        }
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            result.add(new LinkedHashMap<>(row));
        }
        for (String requested : columns) {
            ColumnModel sourceColumn = resolveColumn(model, requested);
            RelationshipExpander.Expansion expansion =
                    expander.resolve(source, model.name(), sourceColumn.name());
            SourceSchema targetSchema = schemaCache.get(expansion.targetSource());
            EntityModel target = targetSchema.entity(expansion.targetEntity());
            ColumnModel targetColumn = resolveColumn(target, expansion.targetColumn());
            Set<Object> values = new LinkedHashSet<>();
            Set<Object> seenKeys = new java.util.HashSet<>();
            for (Map<String, Object> row : rows) {
                Object value = bindable(value(row, sourceColumn.name()), targetColumn);
                if (value != null && values.size() < 200 && seenKeys.add(matchKey(value, targetColumn))) {
                    values.add(value);
                }
            }
            Map<Object, Map<String, Object>> matches = new LinkedHashMap<>();
            if (!values.isEmpty()) {
                SqlStatement statement = builder(targetSchema).selectIn(
                        target, targetColumn.name(), new ArrayList<>(values));
                try (Connection connection = registry.get(expansion.targetSource()).getConnection()) {
                    for (Map<String, Object> match : executeRows(connection, statement, 200)) {
                        matches.putIfAbsent(matchKey(value(match, targetColumn.name()), targetColumn), match);
                    }
                }
            }
            for (int i = 0; i < result.size(); i++) {
                Map<String, Object> expanded = expandedMap(result.get(i));
                Object key = value(rows.get(i), sourceColumn.name());
                expanded.put(requested, key == null ? null : matches.get(matchKey(key, sourceColumn)));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Expansion keys are compared by value, not by Java type: linked columns can
     * differ in width or driver mapping (INT vs BIGINT, Oracle NUMBER as
     * BigDecimal, a whole number beyond 2^53 already turned into a string), and
     * Integer 5 must still match Long 5.
     */
    static Object matchKey(Object value, ColumnModel column) {
        if (value instanceof Number number) {
            BigDecimal decimal = number instanceof BigDecimal big ? big
                    : number instanceof BigInteger big ? new BigDecimal(big)
                    : number instanceof Double || number instanceof Float
                            ? BigDecimal.valueOf(number.doubleValue())
                            : BigDecimal.valueOf(number.longValue());
            return "n:" + decimal.stripTrailingZeros().toPlainString();
        }
        if (value instanceof String text && column.category() == ColumnCategory.NUMBER
                && looksNumeric(text)) {
            return "n:" + new BigDecimal(text).stripTrailingZeros().toPlainString();
        }
        return value;
    }

    /** Turns a whole number that was rendered as a string back into a number for binding. */
    private static Object bindable(Object value, ColumnModel targetColumn) {
        if (value instanceof String text && targetColumn.category() == ColumnCategory.NUMBER
                && looksNumeric(text)) {
            return new BigDecimal(text);
        }
        return value;
    }

    private static boolean looksNumeric(String text) {
        return text.matches("-?\\d+(\\.\\d+)?");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> expandedMap(Map<String, Object> row) {
        Object existing = row.get("_expanded");
        if (existing instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> expanded = new LinkedHashMap<>();
        row.put("_expanded", expanded);
        return expanded;
    }

    private static Object value(Map<String, Object> row, String column) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    static List<String> validateExpansions(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        for (String value : requested) {
            if (value == null) continue;
            for (String column : value.split(",")) {
                if (!column.isBlank()) columns.add(column.trim());
            }
        }
        if (columns.size() > 3) {
            throw new IllegalArgumentException("At most 3 expand columns are allowed");
        }
        return List.copyOf(columns);
    }

    /**
     * Runs one validated, read-only grouped aggregate query.
     * <p>
     * RF-004: a related filter whose link crosses into another database runs
     * as a key lookup — one read-only query per link column on the target
     * source finds the matching target keys, and the base query then narrows
     * to them through an internal IN filter the parser never accepts from a
     * request. A lookup that matched no keys answers with zero rows without
     * touching the base table. Same-source plans keep running inside the
     * statement through {@link AggregateBuilder}, and the two-step
     * cross-source group path applies both filter kinds to its step-1 base
     * query.
     */
    public AggregateResult aggregate(String source, String entity,
                                     Map<String, List<String>> parameters) throws SQLException {
        SourceSchema schema = schemaCache.get(source);
        EntityModel model = schema.entity(entity);
        AggregateSpec spec = aggregateParameterParser.parse(model, parameters);
        List<ResolvedGroup> resolved = resolveRelatedGroups(source, model, spec);
        List<ResolvedFilter> filters = resolveRelatedFilters(source, model, spec);
        List<String> groups = spec.groupBy().stream()
                .map(AggregateSpec.Group::outputName).toList();
        List<ResolvedFilter> joined = filters.stream()
                .filter(ResolvedFilter::sameSource).toList();
        List<ResolvedFilter> crossSource = filters.stream()
                .filter(filter -> !filter.sameSource()).toList();
        AggregateSpec runSpec = spec;
        if (!crossSource.isEmpty()) {
            List<AggregateSpec.InFilter> internal = new ArrayList<>();
            for (List<ResolvedFilter> link : linksByColumn(crossSource).values()) {
                List<Object> keys = matchingKeys(model, link);
                if (keys.isEmpty()) {
                    return emptyFilterResult(schema, model, spec, resolved, groups);
                }
                internal.add(new AggregateSpec.InFilter(link.getFirst().filter().column(), keys));
            }
            runSpec = spec.withInternalInFilters(internal);
        }
        if (resolved.stream().anyMatch(DataQueryService::crossSourceGroup)) {
            return aggregateAcrossSources(source, schema, model, runSpec, resolved, joined,
                    groups);
        }
        DatabaseType databaseType = databaseType(schema);
        AggregateBuilder builder = new AggregateBuilder(
                databaseType, schema.catalog(), schema.schema());
        SqlStatement select = builder.aggregate(model, runSpec, resolved, joined);
        List<String> metrics = builder.metricAliases(model, runSpec, resolved, joined);

        try (Connection connection = registry.get(source).getConnection()) {
            List<Map<String, Object>> rows = executeRows(connection, select, spec.limit());
            return new AggregateResult(groups, metrics, rows);
        }
    }

    /** Hard cap on the step-1 base groups of a cross-source aggregate (RG-004). */
    private static final int MAX_CROSS_SOURCE_GROUPS = 5000;
    /** Distinct link values queried per IN statement in step 2 (RG-004). */
    private static final int CROSS_SOURCE_LOOKUP_BATCH = 500;
    /** Hard cap on the target keys a cross-source related filter may match (RF-004). */
    private static final int MAX_CROSS_SOURCE_FILTER_KEYS = 5000;
    /**
     * The key cap {@link #matchingKeys} enforces; package-private so a
     * focused test can exercise the refusal without seeding five thousand
     * matching rows.
     */
    int crossSourceFilterKeyLimit = MAX_CROSS_SOURCE_FILTER_KEYS;

    /**
     * RG-004: runs an aggregate that groups by a column of a table in another
     * database in two steps. Step 1 runs the same aggregate with every
     * cross-source group rewritten to a plain group on its link column — no
     * limit, because the rows are merged afterwards — capped at
     * {@value #MAX_CROSS_SOURCE_GROUPS} base groups. Step 2 looks up the
     * target column for the distinct non-null link values in the other
     * database, {@value #CROSS_SOURCE_LOOKUP_BATCH} keys per IN statement; a
     * date-bucketed group takes the first day of its bucket from that lookup,
     * so the merge groups exactly what a SQL bucket would have.
     * Step 3 hands both to {@link CrossSourceGroupMerger}, which merges and
     * sorts in Java. Plain and same-source joined groups ride along in step 1
     * unchanged, as do same-source related filters (RF-003) and the internal
     * IN filters carrying cross-source filter keys (RF-004) — step 1's base
     * query is where they all run.
     */
    private AggregateResult aggregateAcrossSources(String source, SourceSchema schema,
                                                   EntityModel model, AggregateSpec spec,
                                                   List<ResolvedGroup> resolved,
                                                   List<ResolvedFilter> filters,
                                                   List<String> groups) throws SQLException {
        List<ResolvedGroup> basePlan = resolved.stream()
                .map(DataQueryService::withoutLink)
                .toList();
        AggregateSpec baseSpec = new AggregateSpec(
                basePlan.stream().map(ResolvedGroup::group).toList(), spec.metrics(),
                spec.equals(), spec.notEquals(), spec.contains(), spec.nullChecks(),
                spec.ranges(), null, null, spec.relatedFilters(), spec.internalInFilters());
        AggregateBuilder builder = new AggregateBuilder(
                databaseType(schema), schema.catalog(), schema.schema());
        SqlStatement select = builder.aggregate(model, baseSpec, basePlan, filters);
        List<String> metrics = builder.metricAliases(model, baseSpec, basePlan, filters);

        List<Map<String, Object>> baseRows;
        try (Connection connection = registry.get(source).getConnection()) {
            baseRows = executeRows(connection, select, MAX_CROSS_SOURCE_GROUPS + 1);
        }
        if (baseRows.size() > MAX_CROSS_SOURCE_GROUPS) {
            throw new IllegalArgumentException("too many groups to combine across databases; "
                    + "add a filter");
        }

        List<CrossSourceGroupMerger.Replacement> replacements = new ArrayList<>();
        for (ResolvedGroup plan : resolved) {
            if (crossSourceGroup(plan)) {
                replacements.add(new CrossSourceGroupMerger.Replacement(
                        plan.group().column(), plan.group().outputName(),
                        plan.targetKey(), targetValues(plan, baseRows)));
            }
        }
        List<CrossSourceGroupMerger.GroupOutput> outputs = spec.groupBy().stream()
                .map(group -> new CrossSourceGroupMerger.GroupOutput(
                        group.outputName(), group.bucket() != null))
                .toList();
        List<CrossSourceGroupMerger.MetricOutput> metricOutputs = new ArrayList<>();
        for (int i = 0; i < spec.metrics().size(); i++) {
            metricOutputs.add(new CrossSourceGroupMerger.MetricOutput(
                    metrics.get(i), spec.metrics().get(i).function()));
        }
        List<Map<String, Object>> rows = CrossSourceGroupMerger.merge(baseRows, outputs,
                replacements, metricOutputs, spec.sort(), spec.limit());
        return new AggregateResult(groups, metrics, rows);
    }

    /** True when the plan groups by a linked column reached through another database. */
    private static boolean crossSourceGroup(ResolvedGroup plan) {
        return plan.related() && !plan.sameSource();
    }

    /** Rewrites a cross-source plan to a plain group on its link column for step 1. */
    private static ResolvedGroup withoutLink(ResolvedGroup plan) {
        if (!crossSourceGroup(plan)) {
            return plan;
        }
        return ResolvedGroup.plain(
                new AggregateSpec.Group(plan.group().column(), (DateBucket) null));
    }

    /**
     * RG-004 step 2: resolves every distinct base link value through the
     * complete relationship path. Each hop reads the current key and the
     * next column from that hop's own source, then the resulting map is used
     * as the input to the next lookup. This also handles paths that remain in
     * the base source for one or more hops before crossing to another source.
     * A date-bucketed group stores the first day of the bucket for the
     * existing single-link path; chain buckets are rejected by the resolver.
     */
    private Map<Object, Object> targetValues(ResolvedGroup plan,
                                             List<Map<String, Object>> baseRows)
            throws SQLException {
        List<ResolvedHop> hops = plan.hops();
        if (hops.size() <= 1) {
            return targetValuesSingleLink(plan, baseRows);
        }

        ColumnModel firstKey = hops.getFirst().targetKey();
        Map<Object, Object> current = new LinkedHashMap<>();
        Set<Object> seenKeys = new LinkedHashSet<>();
        for (Map<String, Object> row : baseRows) {
            Object value = bindable(value(row, plan.group().column()), firstKey);
            if (value != null && seenKeys.add(matchKey(value, firstKey))) {
                current.put(matchKey(value, firstKey), value);
            }
        }

        for (int i = 0; i < hops.size() && !current.isEmpty(); i++) {
            ResolvedHop hop = hops.get(i);
            ColumnModel nextColumn = i + 1 < hops.size()
                    ? hops.get(i + 1).fromColumn() : plan.targetColumn();
            List<Object> values = new ArrayList<>();
            Set<Object> hopKeys = new LinkedHashSet<>();
            for (Object value : current.values()) {
                Object bindable = bindable(value, hop.targetKey());
                if (bindable != null && hopKeys.add(matchKey(bindable, hop.targetKey()))) {
                    values.add(bindable);
                }
            }
            Map<Object, Object> lookupValues = lookupHop(hop, nextColumn, values);
            Map<Object, Object> next = new LinkedHashMap<>();
            for (Map.Entry<Object, Object> entry : current.entrySet()) {
                Object keyValue = bindable(entry.getValue(), hop.targetKey());
                next.put(entry.getKey(), keyValue == null ? null
                        : lookupValues.get(matchKey(keyValue, hop.targetKey())));
            }
            current = next;
        }
        return current;
    }

    /** Keeps the established one-link lookup, including its optional bucket. */
    private Map<Object, Object> targetValuesSingleLink(ResolvedGroup plan,
                                                        List<Map<String, Object>> baseRows)
            throws SQLException {
        EntityModel target = plan.targetEntity();
        ColumnModel key = plan.targetKey();
        ColumnModel column = plan.targetColumn();
        DateBucket bucket = plan.group().bucket();
        List<Object> values = new ArrayList<>();
        Set<Object> seenKeys = new LinkedHashSet<>();
        for (Map<String, Object> row : baseRows) {
            Object value = bindable(value(row, plan.group().column()), key);
            if (value != null && seenKeys.add(matchKey(value, key))) {
                values.add(value);
            }
        }
        if (values.isEmpty()) {
            return Map.of();
        }
        SourceSchema targetSchema = schemaCache.get(plan.targetSource());
        SelectBuilder targetBuilder = builder(targetSchema);
        Map<Object, Object> targets = new LinkedHashMap<>();
        try (Connection connection = registry.get(plan.targetSource()).getConnection()) {
            for (int from = 0; from < values.size(); from += CROSS_SOURCE_LOOKUP_BATCH) {
                List<Object> batch = values.subList(from,
                        Math.min(from + CROSS_SOURCE_LOOKUP_BATCH, values.size()));
                SqlStatement lookup = targetBuilder.selectIn(target, key.name(), batch);
                for (Map<String, Object> match : executeRows(connection, lookup, batch.size())) {
                    Object found = value(match, column.name());
                    targets.putIfAbsent(matchKey(value(match, key.name()), key),
                            bucket == null ? found : DateBucketValue.firstDay(bucket, found));
                }
            }
        }
        return targets;
    }

    /** Reads one relationship hop, returning target-key -> next-column values. */
    private Map<Object, Object> lookupHop(ResolvedHop hop, ColumnModel nextColumn,
                                          List<Object> values) throws SQLException {
        SourceSchema targetSchema = schemaCache.get(hop.targetSource());
        SelectBuilder targetBuilder = builder(targetSchema);
        Map<Object, Object> result = new LinkedHashMap<>();
        try (Connection connection = registry.get(hop.targetSource()).getConnection()) {
            for (int from = 0; from < values.size(); from += CROSS_SOURCE_LOOKUP_BATCH) {
                List<Object> batch = values.subList(from,
                        Math.min(from + CROSS_SOURCE_LOOKUP_BATCH, values.size()));
                SqlStatement lookup = targetBuilder.selectIn(hop.targetEntity(),
                        hop.targetKey().name(), batch);
                for (Map<String, Object> match : executeRows(connection, lookup, batch.size())) {
                    Object key = value(match, hop.targetKey().name());
                    result.putIfAbsent(matchKey(key, hop.targetKey()),
                            value(match, nextColumn.name()));
                }
            }
        }
        return result;
    }

    /**
     * RF-004: cross-source filter plans grouped by their base link column
     * (lower-cased, so two spellings of one column share a lookup), keeping
     * request order. One link column means one target-side key lookup with
     * all its filters ANDed together.
     */
    private static Map<String, List<ResolvedFilter>> linksByColumn(
            List<ResolvedFilter> crossSource) {
        Map<String, List<ResolvedFilter>> links = new LinkedHashMap<>();
        for (ResolvedFilter filter : crossSource) {
            // Filters share one key lookup only when they follow the same link
            // path; a.b and a.c.d start from the same column but end on
            // different tables, so they must not be combined.
            String path = filter.filter().column() + "->"
                    + String.join("->", filter.filter().via());
            links.computeIfAbsent(path.toLowerCase(java.util.Locale.ROOT),
                    column -> new ArrayList<>()).add(filter);
        }
        return links;
    }

    /**
     * RF-004 step 1: the matching target keys of one cross-source link, read
     * with a single read-only {@code SELECT DISTINCT key} on the target
     * source's own connection and builder — the link's filters ANDed with
     * their converted values through the normal filter SQL helpers. They run
     * directly against the target table, not through a {@code LEFT JOIN}, so
     * a {@code neq} keeps its plain {@code <>} meaning here. More than
     * {@link #crossSourceFilterKeyLimit} matching keys is refused: an IN list
     * that size filters nothing worth the crossing. Returned keys are bound
     * with the base link column's type ({@link #bindable}) and deduplicated
     * by value ({@link #matchKey}); nulls drop out, as no base row with a
     * null link can match.
     */
    private List<Object> matchingKeys(EntityModel base, List<ResolvedFilter> link)
            throws SQLException {
        ResolvedFilter first = link.getFirst();
        if (first.hops().size() > 1) {
            return matchingChainKeys(base, link);
        }
        SourceSchema targetSchema = schemaCache.get(first.targetSource());
        SelectBuilder targetBuilder = builder(targetSchema);
        List<SelectBuilder.FilterCondition> conditions = new ArrayList<>(link.size());
        for (ResolvedFilter filter : link) {
            conditions.add(new SelectBuilder.FilterCondition(
                    targetBuilder.quote(filter.targetColumn().name()),
                    filter.filter().operator(), filter.value()));
        }
        SqlStatement lookup = targetBuilder.selectMatchingKeys(
                first.targetEntity(), first.targetKey().name(), conditions);
        List<Map<String, Object>> matches;
        try (Connection connection = registry.get(first.targetSource()).getConnection()) {
            matches = executeRows(connection, lookup, crossSourceFilterKeyLimit + 1);
        }
        if (matches.size() > crossSourceFilterKeyLimit) {
            throw new IllegalArgumentException("too many matching rows in "
                    + first.targetSource() + ":" + first.targetEntity().name()
                    + " to filter across databases; narrow the filter");
        }
        ColumnModel baseColumn = resolveColumn(base, first.filter().column());
        List<Object> keys = new ArrayList<>(matches.size());
        Set<Object> seenKeys = new LinkedHashSet<>();
        for (Map<String, Object> row : matches) {
            Object value = bindable(value(row, first.targetKey().name()), baseColumn);
            if (value != null && seenKeys.add(matchKey(value, baseColumn))) {
                keys.add(value);
            }
        }
        return keys;
    }

    /**
     * RF-005: resolves a cross-source filter chain backwards. The terminal
     * table is filtered first; each preceding hop then selects that hop's key
     * where its foreign-key column is in the keys found so far. The first
     * hop's target keys are the values accepted by the base table's internal
     * IN filter. Every lookup is capped independently, including same-source
     * prefixes. As with the single-link path, {@code neq} is SQL {@code <>}:
     * NULL target values do not match.
     */
    private List<Object> matchingChainKeys(EntityModel base, List<ResolvedFilter> link)
            throws SQLException {
        ResolvedFilter first = link.getFirst();
        List<ResolvedHop> hops = first.hops();

        SourceSchema terminalSchema = schemaCache.get(first.targetSource());
        SelectBuilder terminalBuilder = builder(terminalSchema);
        List<SelectBuilder.FilterCondition> conditions = new ArrayList<>(link.size());
        for (ResolvedFilter filter : link) {
            conditions.add(new SelectBuilder.FilterCondition(
                    terminalBuilder.quote(filter.targetColumn().name()),
                    filter.filter().operator(), filter.value()));
        }
        SqlStatement terminalLookup = terminalBuilder.selectMatchingKeys(
                first.targetEntity(), first.targetKey().name(), conditions);
        List<Object> current = new ArrayList<>();
        Set<Object> seen = new LinkedHashSet<>();
        try (Connection connection = registry.get(first.targetSource()).getConnection()) {
            for (Map<String, Object> row : executeRows(connection, terminalLookup,
                    crossSourceFilterKeyLimit + 1)) {
                Object value = bindable(value(row, first.targetKey().name()), first.targetKey());
                if (value != null && seen.add(matchKey(value, first.targetKey()))) {
                    current.add(value);
                }
            }
        }
        if (current.size() > crossSourceFilterKeyLimit) {
            throw tooManyCrossSourceFilterKeys(first.targetSource(), first.targetEntity());
        }
        if (current.isEmpty()) {
            return List.of();
        }

        for (int i = hops.size() - 1; i >= 1; i--) {
            ResolvedHop hop = hops.get(i);
            current = reverseLookup(hop, hops.get(i - 1).targetKey(), current);
            if (current.isEmpty()) {
                return List.of();
            }
        }

        ColumnModel baseColumn = resolveColumn(base, hops.getFirst().fromColumn().name());
        List<Object> result = new ArrayList<>(current.size());
        seen.clear();
        for (Object value : current) {
            Object bound = bindable(value, baseColumn);
            if (bound != null && seen.add(matchKey(bound, baseColumn))) {
                result.add(bound);
            }
        }
        return result;
    }

    /** Maps one hop's target keys back to the key values of its source entity. */
    private List<Object> reverseLookup(ResolvedHop hop, ColumnModel selectedKey,
                                      List<Object> targetKeys)
            throws SQLException {
        SourceSchema schema = schemaCache.get(hop.fromSource());
        SelectBuilder selectBuilder = builder(schema);
        List<Object> result = new ArrayList<>();
        Set<Object> seen = new LinkedHashSet<>();
        try (Connection connection = registry.get(hop.fromSource()).getConnection()) {
            for (int from = 0; from < targetKeys.size(); from += CROSS_SOURCE_LOOKUP_BATCH) {
                List<Object> batch = targetKeys.subList(from,
                        Math.min(from + CROSS_SOURCE_LOOKUP_BATCH, targetKeys.size()));
                SqlStatement lookup = selectBuilder.selectDistinctIn(hop.fromEntity(),
                        selectedKey.name(), hop.fromColumn().name(), batch);
                for (Map<String, Object> row : executeRows(connection, lookup,
                        crossSourceFilterKeyLimit + 1)) {
                    Object value = bindable(value(row, selectedKey.name()), selectedKey);
                    if (value != null && seen.add(matchKey(value, selectedKey))) {
                        result.add(value);
                        if (result.size() > crossSourceFilterKeyLimit) {
                            throw tooManyCrossSourceFilterKeys(hop.fromSource(),
                                    hop.fromEntity());
                        }
                    }
                }
            }
        }
        return result;
    }

    private IllegalArgumentException tooManyCrossSourceFilterKeys(String source,
                                                                   EntityModel entity) {
        return new IllegalArgumentException("too many matching rows in " + source + ":"
                + entity.name()
                + " to filter across databases; narrow the filter");
    }

    /**
     * RF-004: the answer when a cross-source filter's key lookup matched no
     * target keys — an IN over no keys selects nothing, so the base table is
     * never queried and the rows are simply empty. The reported groups and
     * metric aliases are still validated through the builder, on a copy of
     * the spec without the related filters (the same step-1 group rewrite the
     * two-step read applies when a cross-source group is present).
     */
    private AggregateResult emptyFilterResult(SourceSchema schema, EntityModel model,
                                              AggregateSpec spec, List<ResolvedGroup> resolved,
                                              List<String> groups) {
        List<ResolvedGroup> plan = resolved.stream().anyMatch(DataQueryService::crossSourceGroup)
                ? resolved.stream().map(DataQueryService::withoutLink).toList() : resolved;
        AggregateSpec shape = new AggregateSpec(
                plan.stream().map(ResolvedGroup::group).toList(), spec.metrics(),
                Map.of(), Map.of(), Map.of(), Map.of(), List.of(), null, null);
        AggregateBuilder builder = new AggregateBuilder(
                databaseType(schema), schema.catalog(), schema.schema());
        return new AggregateResult(groups, builder.metricAliases(model, shape, plan), List.of());
    }

    /**
     * RF-002/RF-004: every related filter ({@code operator.fk_column->target_column})
     * becomes a {@link ResolvedFilter} plan through the same graph lookup as a
     * related group; specs without one resolve empty without touching the
     * graph. Same-source plans run inside the statement through
     * {@link AggregateBuilder}; cross-source plans are turned into internal
     * IN filters over their link columns by {@link #aggregate}, which looks
     * the matching target keys up in the other database first.
     */
    private List<ResolvedFilter> resolveRelatedFilters(String source, EntityModel model,
                                                       AggregateSpec spec) {
        if (spec.relatedFilters().isEmpty()) {
            return List.of();
        }
        // Same double guard as related groups: graph-enabled must hold on its
        // own, so a resolver injected into a graph-disabled service is inert.
        RelatedGroupResolver resolver = graphEnabled ? relatedGroupResolver.get() : null;
        if (resolver == null) {
            throw new IllegalArgumentException(
                    "filtering by a related table needs graph-enabled: true");
        }
        return resolver.resolveFilters(source, model, spec);
    }

    /**
     * RG-002/RG-003: every group becomes a plan before the builder runs.
     * Plain groups pass through without touching the graph. A related group
     * needs the graph to find its link: without it (or without an injected
     * resolver) the request is refused, and with it the plan is resolved and
     * handed on, where a same-source link becomes a SQL join and a
     * cross-source link is read in two steps by {@link #aggregateAcrossSources}.
     */
    private List<ResolvedGroup> resolveRelatedGroups(String source, EntityModel model,
                                                     AggregateSpec spec) {
        if (spec.groupBy().stream().noneMatch(group -> group.relatedColumn() != null)) {
            return spec.groupBy().stream().map(ResolvedGroup::plain).toList();
        }
        // Same double guard as expand: graph-enabled must hold on its own, so a
        // resolver injected into a graph-disabled service is inert.
        RelatedGroupResolver resolver = graphEnabled ? relatedGroupResolver.get() : null;
        if (resolver == null) {
            throw new IllegalArgumentException(
                    "grouping by a related table needs graph-enabled: true");
        }
        return resolver.resolve(source, model, spec);
    }

    /**
     * Returns one row selected by the entity's single key column.
     *
     * @throws SourceNotFoundException when the source is not configured
     * @throws EntityNotFoundException when the entity was not discovered
     * @throws IllegalArgumentException when the entity has no single-column key
     *                                  or the key value cannot be converted
     * @throws RowNotFoundException    when no row matches the key
     * @throws SQLException            when the database read fails
     */
    public Map<String, Object> byKey(String source, String entity, String key)
            throws SQLException {
        SourceSchema schema = schemaCache.get(source);
        EntityModel model = schema.entity(entity);
        if (model.keyColumns().size() != 1) {
            throw new IllegalArgumentException("This entity has no single-column key");
        }

        ColumnModel keyColumn = resolveColumn(model, model.keyColumns().getFirst());
        Map<String, Object> equals = new LinkedHashMap<>();
        equals.put(keyColumn.name(), convertKey(keyColumn, key));
        QuerySpec query = new QuerySpec(List.of(), equals, Map.of(), List.of(), 1, null);
        SqlStatement select = builder(schema).select(model, query);

        try (Connection connection = registry.get(source).getConnection();
             PreparedStatement statement = prepare(connection, select, 1);
             ResultSet resultSet = statement.executeQuery()) {
            if (!resultSet.next()) {
                throw new RowNotFoundException(entity);
            }
            return readRow(resultSet);
        }
    }

    private SelectBuilder builder(SourceSchema schema) {
        return new SelectBuilder(databaseType(schema), schema.catalog(), schema.schema());
    }

    private static DatabaseType databaseType(SourceSchema schema) {
        DatabaseType databaseType = DatabaseType.fromId(schema.databaseType());
        if (databaseType == null) {
            throw new IllegalArgumentException(
                    "Unsupported database type: " + schema.databaseType());
        }
        return databaseType;
    }

    private List<Map<String, Object>> executeRows(Connection connection,
                                                  SqlStatement statement,
                                                  int maxRows) throws SQLException {
        try (PreparedStatement prepared = prepare(connection, statement, maxRows);
             ResultSet resultSet = prepared.executeQuery()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            while (resultSet.next()) {
                rows.add(readRow(resultSet));
            }
            return List.copyOf(rows);
        }
    }

    private Long executeCount(Connection connection, SqlStatement statement,
                             int maxRows) throws SQLException {
        try (PreparedStatement prepared = prepare(connection, statement, maxRows);
             ResultSet resultSet = prepared.executeQuery()) {
            return resultSet.next() ? resultSet.getLong(1) : 0L;
        }
    }

    private PreparedStatement prepare(Connection connection, SqlStatement statement,
                                      int maxRows) throws SQLException {
        PreparedStatement prepared = connection.prepareStatement(statement.sql());
        prepared.setQueryTimeout(queryTimeoutSeconds());
        prepared.setMaxRows(maxRows);
        List<Object> parameters = statement.parameters();
        for (int i = 0; i < parameters.size(); i++) {
            prepared.setObject(i + 1, parameters.get(i));
        }
        return prepared;
    }

    /** Whole seconds for {@link PreparedStatement#setQueryTimeout}; 0 means no timeout. */
    private int queryTimeoutSeconds() {
        if (queryTimeout.isZero() || queryTimeout.isNegative()) {
            return 0;
        }
        return (int) Math.max(1L, Math.ceilDiv(queryTimeout.toMillis(), 1000L));
    }

    private static Map<String, Object> readRow(ResultSet resultSet) throws SQLException {
        ResultSetMetaData metadata = resultSet.getMetaData();
        int columnCount = metadata.getColumnCount();
        Map<String, Object> row = new LinkedHashMap<>(columnCount * 2);
        for (int i = 1; i <= columnCount; i++) {
            row.put(metadata.getColumnLabel(i), readValue(resultSet, metadata, i));
        }
        return row;
    }

    private static Object readValue(ResultSet resultSet, ResultSetMetaData metadata,
                                    int index) throws SQLException {
        int sqlType = metadata.getColumnType(index);
        if (isBinary(sqlType)) {
            return null;
        }
        String temporal = readTemporal(resultSet, metadata, index, sqlType);
        if (temporal != null) {
            return temporal.isEmpty() ? null : temporal;
        }
        Object value = resultSet.getObject(index);
        if (value instanceof Number number) {
            return toJsonNumber(number);
        }
        if (value == null || value instanceof Boolean || value instanceof String) {
            return value;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant().toString();
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate().toString();
        }
        if (value instanceof java.sql.Time time) {
            return time.toLocalTime().toString();
        }
        if (value instanceof LocalDate date) {
            return date.toString();
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        }
        if (value instanceof LocalTime time) {
            return time.toString();
        }
        if (value instanceof Instant instant) {
            return instant.toString();
        }
        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        }
        if (value instanceof OffsetTime time) {
            return time.toString();
        }
        if (value instanceof ZonedDateTime dateTime) {
            return dateTime.toString();
        }
        if (value instanceof byte[]) {
            return null;
        }
        return String.valueOf(value);
    }

    /**
     * Reads timestamp columns through the java.time API so a value stored without
     * a time zone is not shifted by the JVM's default zone (java.sql.Timestamp
     * would interpret it in that zone and then print it as UTC).
     *
     * @return the ISO-8601 text, an empty string for SQL NULL, or null when the
     *         column is not a timestamp or the driver cannot convert it (the caller
     *         then falls back to getObject)
     */
    private static String readTemporal(ResultSet resultSet, ResultSetMetaData metadata,
                                       int index, int sqlType) {
        if (sqlType != Types.TIMESTAMP && sqlType != Types.TIMESTAMP_WITH_TIMEZONE) {
            return null;
        }
        String typeName;
        try {
            typeName = String.valueOf(metadata.getColumnTypeName(index)).toLowerCase(java.util.Locale.ROOT);
        } catch (SQLException e) {
            typeName = "";
        }
        boolean withZone = sqlType == Types.TIMESTAMP_WITH_TIMEZONE
                || typeName.contains("timestamptz") || typeName.contains("time zone");
        try {
            if (withZone) {
                OffsetDateTime value = resultSet.getObject(index, OffsetDateTime.class);
                return value == null ? "" : value.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }
            LocalDateTime value = resultSet.getObject(index, LocalDateTime.class);
            return value == null ? "" : value.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (SQLException | RuntimeException unsupported) {
            return null;
        }
    }

    /** Largest integer a JavaScript number holds exactly (2^53 - 1). */
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    /**
     * Keeps numbers as numbers unless they are whole numbers beyond JavaScript's
     * safe integer range, which are returned as strings (for example large
     * BIGINT keys) so a browser cannot round them to a different value.
     */
    static Object toJsonNumber(Number number) {
        if (number instanceof Long value) {
            return Math.abs(value) > MAX_SAFE_INTEGER || value == Long.MIN_VALUE
                    ? Long.toString(value) : value;
        }
        if (number instanceof BigInteger value) {
            return value.abs().compareTo(BigInteger.valueOf(MAX_SAFE_INTEGER)) > 0
                    ? value.toString() : value;
        }
        if (number instanceof BigDecimal value) {
            boolean whole = value.signum() == 0 || value.stripTrailingZeros().scale() <= 0;
            if (whole && value.abs().compareTo(BigDecimal.valueOf(MAX_SAFE_INTEGER)) > 0) {
                return value.toPlainString();
            }
            return value;
        }
        return number;
    }

    private static boolean isBinary(int sqlType) {
        return sqlType == Types.BINARY
                || sqlType == Types.VARBINARY
                || sqlType == Types.LONGVARBINARY
                || sqlType == Types.BLOB;
    }

    /** Resolves a key column to its discovered model, ignoring case. */
    private static ColumnModel resolveColumn(EntityModel entity, String requested) {
        for (ColumnModel column : entity.columns()) {
            if (column.name().equalsIgnoreCase(requested)) {
                return column;
            }
        }
        throw new IllegalArgumentException(
                "Unknown column '" + requested + "' for entity '" + entity.name() + "'");
    }

    /**
     * Converts a URL path key to a bind value for the key column. Unlike the
     * query parser, {@link ColumnCategory#OTHER} columns keep the raw string
     * so single-column keys such as UUIDs can still be queried.
     */
    private static Object convertKey(ColumnModel column, String rawValue) {
        if (rawValue == null) {
            throw new IllegalArgumentException("A key value is required");
        }
        try {
            return switch (column.category()) {
                case NUMBER -> new BigDecimal(rawValue.trim());
                case BOOLEAN -> parseBoolean(column, rawValue.trim());
                case DATE -> LocalDate.parse(rawValue.trim(), DateTimeFormatter.ISO_LOCAL_DATE);
                case TIMESTAMP -> parseTimestamp(rawValue.trim());
                case TEXT, OTHER -> rawValue;
            };
        } catch (DateTimeParseException | NumberFormatException ex) {
            throw new IllegalArgumentException(
                    "Invalid value '" + rawValue + "' for column '" + column.name() + "'");
        }
    }

    private static Boolean parseBoolean(ColumnModel column, String value) {
        if ("true".equalsIgnoreCase(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException(
                "Invalid value '" + value + "' for column '" + column.name() + "'");
    }

    /** A timestamp with a UTC offset is an instant; otherwise a local date-time. */
    private static Object parseTimestamp(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException notAnInstant) {
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        }
    }

    /** One column of an entity descriptor. */
    public record ColumnDescriptor(String name, String type, String category,
                                   boolean nullable) {
    }

    /**
     * One entity of a source's entity list. The schema version (DR-008) travels
     * on every descriptor instead of a new envelope, so the listing keeps its
     * historical bare-array shape; all descriptors of one listing carry the
     * same value, which also names the {@code X-Schema-Version} header.
     */
    public record EntityDescriptor(String name, String kind, List<String> keyColumns,
                                   List<ColumnDescriptor> columns, String schemaVersion) {

        public EntityDescriptor {
            keyColumns = List.copyOf(keyColumns);
            columns = List.copyOf(columns);
        }
    }

    /** One page of rows plus the paging metadata. */
    public record DataPage(List<Map<String, Object>> items, Long total, int limit,
                           Integer offset) {

        public DataPage {
            items = List.copyOf(items);
        }
    }

    /** Aggregate column metadata and result rows. */
    public record AggregateResult(List<String> groups, List<String> metrics,
                                  List<Map<String, Object>> rows) {
        public AggregateResult {
            groups = List.copyOf(groups);
            metrics = List.copyOf(metrics);
            rows = List.copyOf(rows);
        }
    }
}
