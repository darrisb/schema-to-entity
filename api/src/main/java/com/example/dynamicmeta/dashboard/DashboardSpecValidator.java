package com.example.dynamicmeta.dashboard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import com.example.dynamicmeta.connection.DatabaseType;
import com.example.dynamicmeta.data.AggregateBuilder;
import com.example.dynamicmeta.data.AggregateParameterParser;
import com.example.dynamicmeta.data.AggregateSpec;
import com.example.dynamicmeta.data.DateBucket;
import com.example.dynamicmeta.data.EntityModel;
import com.example.dynamicmeta.data.EntityNotFoundException;
import com.example.dynamicmeta.data.MissingLinkException;
import com.example.dynamicmeta.data.QueryParameterParser;
import com.example.dynamicmeta.data.RelatedGroupResolver;
import com.example.dynamicmeta.data.ResolvedFilter;
import com.example.dynamicmeta.data.ResolvedGroup;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SourceNotFoundException;
import com.example.dynamicmeta.data.SourceSchema;
import com.example.dynamicmeta.graph.GraphIds;

/**
 * Checks a dashboard spec. {@link #validateStructure(DashboardSpec)} checks
 * the shape: which fields a widget of each type must and must not have,
 * simple bounds, and — when the spec carries one — the optional
 * {@link DashboardInterpretation}. {@link #validate(DashboardSpec)} runs that
 * first and, when
 * the shape is fine, checks every widget's query against the cached schema by
 * turning it into the same parameter map the data endpoints receive and
 * running the real parsers, so a valid spec is exactly a query the data API
 * accepts. Both collect every problem instead of stopping at the first, so
 * the messages can be sent back to the LLM. Widget text never reaches SQL:
 * it only flows through these parameter maps and parsers.
 * <p>
 * A related group ({@code fk_column->target_column}) and a related filter
 * ({@code operator.fk_column->target_column}) are resolved with the same
 * {@link RelatedGroupResolver} the aggregate endpoint uses — when the
 * validator was built with one — and the statement is then planned the same
 * way: a same-source link as a join, a cross-source link through the
 * endpoint's two-step base plan. Resolver failures (a proposed link, a
 * missing target column, a value that cannot be converted for the target
 * column) are reported as widget errors. Related filters work on kpis and
 * charts only: a table widget runs a plain row query, so the structure check
 * refuses a related filter on a table. The interpretation's starting entity,
 * when the spec carries one, is resolved against the cached schema the same
 * way a widget's entity is.
 */
public final class DashboardSpecValidator {

    private static final int MAX_TITLE_LENGTH = 120;
    private static final int MAX_DESCRIPTION_LENGTH = 300;
    private static final int MAX_WIDGETS = 8;
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9_-]{1,32}");
    /**
     * Filter keys must carry an operator prefix, so a spec can never slip a
     * reserved parameter such as limit, group or fields in through filters.
     * A key may also name a column reached through a link chain,
     * {@code operator.fk_column->intermediate_column->target_column}, with
     * up to three arrows and no part carrying a dot or whitespace.
     */
    private static final Pattern FILTER_KEY_PATTERN =
            Pattern.compile("(eq|neq|gt|gte|lt|lte|contains|isnull)\\.[^.\\s>]+"
                    + "(?:->[^.\\s>]+){0,3}");
    private static final int MAX_METRIC_OUTPUTS = 5;
    private static final int MAX_FIELDS = 12;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_FILTERS = 10;
    private static final int MAX_INTERPRETATION_TEXT_LENGTH = 200;
    private static final int MAX_INTERPRETATION_FILTERS = 8;
    private static final int MAX_INTERPRETATION_ASSUMPTIONS = 5;

    private final SchemaCache schemaCache;
    private final QueryParameterParser queryParameterParser;
    private final AggregateParameterParser aggregateParameterParser;
    private final RelatedGroupResolver relatedGroupResolver;

    /**
     * Creates a validator that checks widget queries against the cached
     * schemas without related-group or related-filter support: a widget
     * grouping or filtering by a linked table fails exactly as the aggregate
     * endpoint fails when the graph is off.
     */
    public DashboardSpecValidator(SchemaCache schemaCache,
                                  QueryParameterParser queryParameterParser) {
        this(schemaCache, queryParameterParser, null);
    }

    /**
     * Creates a validator that checks widget queries against the schemas
     * cached for the data API, with the same page-size bounds the endpoints
     * enforce, and resolves related groups and related filters with the
     * given resolver (null when the graph is unavailable, which rejects both
     * like the endpoint does).
     */
    public DashboardSpecValidator(SchemaCache schemaCache,
                                  QueryParameterParser queryParameterParser,
                                  RelatedGroupResolver relatedGroupResolver) {
        this.schemaCache = Objects.requireNonNull(schemaCache, "schemaCache");
        this.queryParameterParser =
                Objects.requireNonNull(queryParameterParser, "queryParameterParser");
        this.aggregateParameterParser = new AggregateParameterParser(queryParameterParser);
        this.relatedGroupResolver = relatedGroupResolver;
    }

    /** Validates a spec's structure and returns every problem found. */
    public static DashboardValidationResult validateStructure(DashboardSpec spec) {
        if (spec == null) {
            return new DashboardValidationResult(List.of("spec is missing"));
        }
        List<String> errors = new ArrayList<>();
        validateTitle(spec.title(), errors);
        validateInterpretation(spec.interpretation(), errors);
        List<DashboardWidget> widgets = spec.widgets();
        if (widgets.isEmpty()) {
            errors.add("spec must have at least one widget");
        } else if (widgets.size() > MAX_WIDGETS) {
            errors.add("spec must have at most " + MAX_WIDGETS + " widgets, found " + widgets.size());
        }
        Set<String> seenIds = new HashSet<>();
        for (int i = 0; i < widgets.size(); i++) {
            DashboardWidget widget = widgets.get(i);
            String prefix = prefix(widget, i);
            validateId(widget, prefix, seenIds, errors);
            validateWidget(widget, prefix, errors);
        }
        return new DashboardValidationResult(errors);
    }

    /**
     * Validates the structure first; only a structurally valid spec has its
     * widget queries checked against the schema. Every problem is reported
     * at once, prefixed with the widget id so the messages can be mapped back.
     */
    public DashboardValidationResult validate(DashboardSpec spec) {
        DashboardValidationResult structure = validateStructure(spec);
        if (!structure.isValid()) {
            return structure;
        }
        List<DashboardWidget> widgets = spec.widgets();
        List<String> errors = new ArrayList<>();
        Set<String> missingLinks = new LinkedHashSet<>();
        validateInterpretationEntity(spec.interpretation(), errors);
        for (int i = 0; i < widgets.size(); i++) {
            DashboardWidget widget = widgets.get(i);
            String prefix = prefix(widget, i);
            if (DashboardWidget.TYPE_TABLE.equals(widget.type())) {
                validateTableQuery(widget, prefix, errors);
            } else {
                validateAggregateQuery(widget, prefix, errors, missingLinks);
            }
        }
        return new DashboardValidationResult(errors, List.copyOf(missingLinks));
    }

    private void validateAggregateQuery(DashboardWidget widget, String prefix,
                                        List<String> errors, Set<String> missingLinks) {
        ResolvedEntity resolved = resolveEntity(widget, prefix, errors);
        if (resolved == null) {
            return;
        }
        AggregateSpec spec;
        try {
            spec = aggregateParameterParser.parse(resolved.entity(),
                    WidgetQueryParameters.toParameters(widget));
        } catch (MissingLinkException exception) {
            missingLinks.add(GraphIds.columnId(exception.source(), exception.entity(),
                    exception.column()));
            errors.add(prefix + ": " + exception.getMessage());
            return;
        } catch (IllegalArgumentException exception) {
            errors.add(prefix + ": " + exception.getMessage());
            return;
        }
        List<ResolvedGroup> plan;
        try {
            plan = resolveGroups(widget.entity(), resolved, spec);
        } catch (MissingLinkException exception) {
            missingLinks.add(GraphIds.columnId(exception.source(), exception.entity(),
                    exception.column()));
            errors.add(prefix + ": " + exception.getMessage());
            return;
        } catch (IllegalArgumentException exception) {
            errors.add(prefix + ": " + exception.getMessage());
            return;
        }
        List<ResolvedFilter> filters;
        try {
            filters = resolveFilters(widget.entity(), resolved, spec);
        } catch (MissingLinkException exception) {
            missingLinks.add(GraphIds.columnId(exception.source(), exception.entity(),
                    exception.column()));
            errors.add(prefix + ": " + exception.getMessage());
            return;
        } catch (IllegalArgumentException exception) {
            errors.add(prefix + ": " + exception.getMessage());
            return;
        }
        List<String> groupNames = spec.groupBy().stream()
                .map(AggregateSpec.Group::outputName).toList();
        List<String> metricNames;
        try {
            metricNames = metricNames(resolved, spec, plan, filters);
        } catch (IllegalArgumentException exception) {
            errors.add(prefix + ": " + exception.getMessage());
            return;
        }
        checkOutputName("x", widget.x(), groupNames, prefix, errors);
        for (String y : widget.y()) {
            checkOutputName("y", y, metricNames, prefix, errors);
        }
    }

    private void validateTableQuery(DashboardWidget widget, String prefix,
                                    List<String> errors) {
        ResolvedEntity resolved = resolveEntity(widget, prefix, errors);
        if (resolved == null) {
            return;
        }
        try {
            queryParameterParser.parse(resolved.entity(),
                    WidgetQueryParameters.toParameters(widget));
        } catch (IllegalArgumentException exception) {
            errors.add(prefix + ": " + exception.getMessage());
        }
    }

    /**
     * Resolves the widget's {@code source:entity} to the cached schema and
     * entity, reporting {@code unknown entity <entity>} for an unknown source
     * or entity, exactly like the data endpoints answer. Returns null after
     * reporting.
     */
    private ResolvedEntity resolveEntity(DashboardWidget widget, String prefix,
                                         List<String> errors) {
        String entity = widget.entity();
        if (entity == null || entity.isBlank()) {
            errors.add(prefix + ": entity is required");
            return null;
        }
        int colon = entity.indexOf(':');
        if (colon <= 0) {
            errors.add(prefix + ": entity must be 'source:entity', found '" + entity + "'");
            return null;
        }
        try {
            SourceSchema schema = schemaCache.get(entity.substring(0, colon));
            return new ResolvedEntity(schema, schema.entity(entity.substring(colon + 1)));
        } catch (SourceNotFoundException | EntityNotFoundException exception) {
            errors.add(prefix + ": unknown entity " + entity);
            return null;
        }
    }

    /**
     * Plans the widget's groups exactly as {@link com.example.dynamicmeta.data.DataQueryService}
     * does: plain groups pass through, related groups resolve through the
     * graph's {@link RelatedGroupResolver} and are refused with the resolver's
     * own message when no link is usable. Without a resolver — the graph is
     * off — a related group is refused with the endpoint's message.
     */
    private List<ResolvedGroup> resolveGroups(String entityId, ResolvedEntity resolved,
                                              AggregateSpec spec) {
        if (spec.groupBy().stream().noneMatch(group -> group.relatedColumn() != null)) {
            return spec.groupBy().stream().map(ResolvedGroup::plain).toList();
        }
        if (relatedGroupResolver == null) {
            throw new IllegalArgumentException(
                    "grouping by a related table needs graph-enabled: true");
        }
        return relatedGroupResolver.resolve(entityId.substring(0, entityId.indexOf(':')),
                resolved.entity(), spec);
    }

    /**
     * Plans the widget's related filters exactly as {@link
     * com.example.dynamicmeta.data.DataQueryService} does: a spec without one
     * resolves empty without touching the graph, and each filter gets the same
     * link lookup and value conversion a related group uses, with cross-source
     * links reserved for the endpoint's key-lookup step. Without a resolver —
     * the graph is off — a related filter is refused with the endpoint's
     * message.
     */
    private List<ResolvedFilter> resolveFilters(String entityId, ResolvedEntity resolved,
                                                AggregateSpec spec) {
        if (spec.relatedFilters().isEmpty()) {
            return List.of();
        }
        if (relatedGroupResolver == null) {
            throw new IllegalArgumentException(
                    "filtering by a related table needs graph-enabled: true");
        }
        return relatedGroupResolver.resolveFilters(
                entityId.substring(0, entityId.indexOf(':')), resolved.entity(), spec);
    }

    /**
     * The metric output names the aggregate endpoint would return, resolved
     * by the real {@link AggregateBuilder} with the endpoint's joined-filter
     * overload, so same-source related groups and related filters are
     * accepted through their join plan. The statement is built first — the
     * same pure path {@link com.example.dynamicmeta.data.DataQueryService}
     * runs for the aggregate endpoint — so groups, metrics and the sort name
     * are validated exactly as the data API validates them. A cross-source
     * related filter is not part of any statement here: the endpoint would
     * run it as a key lookup, and its link and value were already checked by
     * {@link RelatedGroupResolver#resolveFilters}. A cross-source group plan
     * is built from the endpoint's step-1 base plan instead (related groups
     * rewritten to their plain link columns, no sort), which the two-step
     * read then merges; its sort is checked against the output names the
     * merged rows carry, as {@link com.example.dynamicmeta.data.CrossSourceGroupMerger}
     * does at run time.
     */
    private static List<String> metricNames(ResolvedEntity resolved, AggregateSpec spec,
                                            List<ResolvedGroup> plan,
                                            List<ResolvedFilter> filters) {
        DatabaseType databaseType = DatabaseType.fromId(resolved.schema().databaseType());
        if (databaseType == null) {
            throw new IllegalArgumentException(
                    "Unsupported database type: " + resolved.schema().databaseType());
        }
        AggregateBuilder builder = new AggregateBuilder(databaseType,
                resolved.schema().catalog(), resolved.schema().schema());
        boolean crossSource = plan.stream()
                .anyMatch(group -> group.related() && !group.sameSource());
        if (!crossSource) {
            List<ResolvedFilter> joined = filters.stream()
                    .filter(ResolvedFilter::sameSource).toList();
            AggregateSpec joinedSpec = withJoinedFilters(spec, joined);
            builder.aggregate(resolved.entity(), joinedSpec, plan, joined);
            return builder.metricAliases(resolved.entity(), joinedSpec, plan, joined);
        }
        List<ResolvedGroup> basePlan = plan.stream()
                .map(DashboardSpecValidator::withoutLink).toList();
        AggregateSpec baseSpec = new AggregateSpec(
                basePlan.stream().map(ResolvedGroup::group).toList(), spec.metrics(),
                spec.equals(), spec.notEquals(), spec.contains(), spec.nullChecks(),
                spec.ranges(), null, null);
        builder.aggregate(resolved.entity(), baseSpec, basePlan);
        List<String> metrics = builder.metricAliases(resolved.entity(), baseSpec, basePlan);
        checkCrossSourceSort(spec, metrics);
        return metrics;
    }

    /**
     * The spec narrowed to the related filters that became join plans: the
     * builder refuses related filters it was not handed plans for, and a
     * cross-source filter is executed as a key lookup, never as a join.
     */
    private static AggregateSpec withJoinedFilters(AggregateSpec spec,
                                                   List<ResolvedFilter> joined) {
        if (joined.size() == spec.relatedFilters().size()) {
            return spec;
        }
        return new AggregateSpec(spec.groupBy(), spec.metrics(), spec.equals(), spec.notEquals(),
                spec.contains(), spec.nullChecks(), spec.ranges(), spec.sort(), spec.limit(),
                joined.stream().map(ResolvedFilter::filter).toList());
    }

    /** Mirrors the data service's rewrite of a cross-source group to its link column. */
    private static ResolvedGroup withoutLink(ResolvedGroup plan) {
        if (!plan.related() || plan.sameSource()) {
            return plan;
        }
        return ResolvedGroup.plain(
                new AggregateSpec.Group(plan.group().column(), (DateBucket) null));
    }

    /**
     * Rejects a sort the merged cross-source rows could not answer with,
     * naming the same error the two-step read throws: the sort must be one of
     * the spec's group output names or metric aliases.
     */
    private static void checkCrossSourceSort(AggregateSpec spec, List<String> metrics) {
        AggregateSpec.Sort sort = spec.sort();
        if (sort == null) {
            return;
        }
        boolean known = spec.groupBy().stream()
                .map(AggregateSpec.Group::outputName)
                .anyMatch(sort.column()::equalsIgnoreCase)
                || metrics.stream().anyMatch(sort.column()::equalsIgnoreCase);
        if (!known) {
            throw new IllegalArgumentException(
                    "Unknown aggregate sort column '" + sort.column() + "'");
        }
    }

    /**
     * Reports a chart output name that is not one of the query's own output
     * names (matched ignoring case, like the parsers match columns), listing
     * the allowed names. An absent name is not a query problem.
     */
    private static void checkOutputName(String kind, String requested, List<String> allowed,
                                        String prefix, List<String> errors) {
        if (requested == null || requested.isBlank()) {
            return;
        }
        boolean known = allowed.stream().anyMatch(requested::equalsIgnoreCase);
        if (!known) {
            errors.add(prefix + ": unknown " + kind + " name '" + requested
                    + "'; allowed names: " + allowedNames(allowed));
        }
    }

    private static String allowedNames(List<String> names) {
        return names.isEmpty() ? "none" : String.join(", ", names);
    }

    /** One widget's resolved entity together with the schema it came from. */
    private record ResolvedEntity(SourceSchema schema, EntityModel entity) {
    }

    private static void validateTitle(String title, List<String> errors) {
        if (title == null || title.isBlank()) {
            errors.add("spec: title is required");
        } else if (title.length() > MAX_TITLE_LENGTH) {
            errors.add("spec: title must be at most " + MAX_TITLE_LENGTH + " characters, found " + title.length());
        }
    }

    /**
     * Bounds the optional interpretation: the restatement is required when an
     * interpretation is present, every other text is plain display text of at
     * most 200 characters, and the filter and assumption lists are capped. A
     * spec without an interpretation (any older spec) checks nothing here.
     * Whether the named starting entity exists is a schema question and is
     * checked by {@link #validateInterpretationEntity}.
     */
    private static void validateInterpretation(DashboardInterpretation interpretation,
                                               List<String> errors) {
        if (interpretation == null) {
            return;
        }
        String restated = interpretation.restated();
        if (restated == null || restated.isBlank()) {
            errors.add("interpretation: restated is required");
        } else {
            validateInterpretationText("restated", restated, errors);
        }
        validateInterpretationText("measure", interpretation.measure(), errors);
        validateInterpretationText("from", interpretation.from(), errors);
        validateInterpretationText("breakdown", interpretation.breakdown(), errors);
        if (interpretation.filters().size() > MAX_INTERPRETATION_FILTERS) {
            errors.add("interpretation: at most " + MAX_INTERPRETATION_FILTERS
                    + " filters are allowed, found " + interpretation.filters().size());
        }
        for (String filter : interpretation.filters()) {
            validateInterpretationText("filter", filter, errors);
        }
        if (interpretation.assumptions().size() > MAX_INTERPRETATION_ASSUMPTIONS) {
            errors.add("interpretation: at most " + MAX_INTERPRETATION_ASSUMPTIONS
                    + " assumptions are allowed, found " + interpretation.assumptions().size());
        }
        for (String assumption : interpretation.assumptions()) {
            validateInterpretationText("assumption", assumption, errors);
        }
    }

    /**
     * One interpretation text is optional plain-language text, so only its
     * length is checked: null and at most 200 characters are both acceptable.
     */
    private static void validateInterpretationText(String field, String text,
                                                   List<String> errors) {
        if (text != null && text.length() > MAX_INTERPRETATION_TEXT_LENGTH) {
            errors.add("interpretation: " + field + " must be at most "
                    + MAX_INTERPRETATION_TEXT_LENGTH + " characters, found " + text.length());
        }
    }

    /**
     * Resolves the interpretation's starting entity against the cached schema
     * the same way a widget resolves its own: a {@code from} that is not a
     * {@code source:entity} the data API knows is reported as
     * {@code interpretation: unknown entity <from>}. Only the leading token
     * is resolved, so descriptive text after the entity is ignored. An absent
     * or blank {@code from} names no entity and passes.
     */
    private void validateInterpretationEntity(DashboardInterpretation interpretation,
                                              List<String> errors) {
        if (interpretation == null || interpretation.from() == null
                || interpretation.from().isBlank()) {
            return;
        }
        // Models sometimes follow the entity with prose ("sales:order_items
        // line totals, grouped by ..."); only the leading source:entity token
        // names the entity, so that is what is resolved and reported.
        String from = interpretation.from().strip().split("[\\s,;(]", 2)[0];
        int colon = from.indexOf(':');
        if (colon <= 0) {
            errors.add("interpretation: unknown entity " + from);
            return;
        }
        try {
            schemaCache.get(from.substring(0, colon)).entity(from.substring(colon + 1));
        } catch (SourceNotFoundException | EntityNotFoundException exception) {
            errors.add("interpretation: unknown entity " + from);
        }
    }

    private static String prefix(DashboardWidget widget, int index) {
        if (widget.id() != null && ID_PATTERN.matcher(widget.id()).matches()) {
            return widget.id();
        }
        return "widget " + (index + 1);
    }

    private static void validateId(DashboardWidget widget, String prefix, Set<String> seenIds,
            List<String> errors) {
        String id = widget.id();
        if (id == null || id.isBlank()) {
            errors.add(prefix + ": id is required");
            return;
        }
        if (!ID_PATTERN.matcher(id).matches()) {
            errors.add(prefix + ": id must match [a-z0-9_-]{1,32}, found '" + id + "'");
            return;
        }
        if (!seenIds.add(id)) {
            errors.add(prefix + ": id '" + id + "' is used more than once");
        }
    }

    private static void validateWidget(DashboardWidget widget, String prefix, List<String> errors) {
        validateType(widget.type(), prefix, errors);
        validateWidgetTitle(widget.title(), prefix, errors);
        validateDescription(widget.description(), prefix, errors);
        validateFormat(widget.format(), prefix, errors);
        validateLimit(widget.limit(), prefix, errors);
        if (widget.filters().size() > MAX_FILTERS) {
            errors.add(prefix + ": at most " + MAX_FILTERS + " filters are allowed, found "
                    + widget.filters().size());
        }
        boolean aggregate = !DashboardWidget.TYPE_TABLE.equals(widget.type());
        for (String key : widget.filters().keySet()) {
            if (key != null && key.contains("->") && !aggregate) {
                errors.add(prefix + ": related filters work on charts and KPIs, not tables");
            } else if (key == null || !FILTER_KEY_PATTERN.matcher(key).matches()) {
                errors.add(prefix + ": filter '" + key + "' must be operator.column or"
                        + " operator.fk_column->target_column, for example eq.status,"
                        + " gte.created_at or neq.order_id->status (operators: eq, neq, gt,"
                        + " gte, lt, lte, contains, isnull)");
            }
        }
        switch (widget.type() == null ? "" : widget.type()) {
            case DashboardWidget.TYPE_KPI -> validateKpi(widget, prefix, errors);
            case DashboardWidget.TYPE_BAR_CHART -> validateBarChart(widget, prefix, errors);
            case DashboardWidget.TYPE_LINE_CHART -> validateLineChart(widget, prefix, errors);
            case DashboardWidget.TYPE_TABLE -> validateTable(widget, prefix, errors);
            default -> {
                // Unknown type already reported; nothing else to check.
            }
        }
    }

    private static void validateType(String type, String prefix, List<String> errors) {
        boolean known = DashboardWidget.TYPE_KPI.equals(type)
                || DashboardWidget.TYPE_BAR_CHART.equals(type)
                || DashboardWidget.TYPE_LINE_CHART.equals(type)
                || DashboardWidget.TYPE_TABLE.equals(type);
        if (!known) {
            errors.add(prefix + ": type must be one of " + DashboardWidget.TYPE_KPI + ", "
                    + DashboardWidget.TYPE_BAR_CHART + ", " + DashboardWidget.TYPE_LINE_CHART + ", "
                    + DashboardWidget.TYPE_TABLE + ", found '" + type + "'");
        }
    }

    private static void validateWidgetTitle(String title, String prefix, List<String> errors) {
        if (title == null || title.isBlank()) {
            errors.add(prefix + ": title is required");
        } else if (title.length() > MAX_TITLE_LENGTH) {
            errors.add(prefix + ": title must be at most " + MAX_TITLE_LENGTH + " characters, found "
                    + title.length());
        }
    }

    /**
     * Descriptions are optional plain-language text, so only their length is
     * checked: null, blank and at most 300 characters are all acceptable.
     */
    private static void validateDescription(String description, String prefix,
                                            List<String> errors) {
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            errors.add(prefix + ": description must be at most " + MAX_DESCRIPTION_LENGTH
                    + " characters, found " + description.length());
        }
    }

    private static void validateFormat(String format, String prefix, List<String> errors) {
        if (format == null) {
            return;
        }
        boolean known = DashboardWidget.FORMAT_NUMBER.equals(format)
                || DashboardWidget.FORMAT_CURRENCY.equals(format)
                || DashboardWidget.FORMAT_PERCENT.equals(format);
        if (!known) {
            errors.add(prefix + ": format must be one of " + DashboardWidget.FORMAT_NUMBER + ", "
                    + DashboardWidget.FORMAT_CURRENCY + ", " + DashboardWidget.FORMAT_PERCENT
                    + ", found '" + format + "'");
        }
    }

    private static void validateLimit(Integer limit, String prefix, List<String> errors) {
        if (limit != null && (limit < 1 || limit > MAX_LIMIT)) {
            errors.add(prefix + ": limit must be between 1 and " + MAX_LIMIT + ", found " + limit);
        }
    }

    private static void validateKpi(DashboardWidget widget, String prefix, List<String> errors) {
        if (widget.metrics().isEmpty()) {
            errors.add(prefix + ": kpi needs at least one metric");
        }
        if (!widget.fields().isEmpty()) {
            errors.add(prefix + ": kpi must not have fields");
        }
        if (widget.y().size() != 1) {
            errors.add(prefix + ": kpi must have exactly one y name, found " + widget.y().size());
        }
    }

    private static void validateBarChart(DashboardWidget widget, String prefix, List<String> errors) {
        validateChart(widget, prefix, errors);
        if (widget.y().size() != 1) {
            errors.add(prefix + ": bar-chart must have exactly one y name, found " + widget.y().size());
        }
    }

    private static void validateLineChart(DashboardWidget widget, String prefix, List<String> errors) {
        validateChart(widget, prefix, errors);
        if (widget.y().isEmpty() || widget.y().size() > MAX_METRIC_OUTPUTS) {
            errors.add(prefix + ": line-chart must have between 1 and " + MAX_METRIC_OUTPUTS
                    + " y names, found " + widget.y().size());
        }
    }

    private static void validateChart(DashboardWidget widget, String prefix, List<String> errors) {
        if (widget.groupBy().isEmpty()) {
            errors.add(prefix + ": " + widget.type() + " needs at least one groupBy");
        }
        if (widget.metrics().isEmpty()) {
            errors.add(prefix + ": " + widget.type() + " needs at least one metric");
        }
        if (widget.x() == null || widget.x().isBlank()) {
            errors.add(prefix + ": " + widget.type() + " needs an x name");
        }
    }

    private static void validateTable(DashboardWidget widget, String prefix, List<String> errors) {
        if (!widget.metrics().isEmpty()) {
            errors.add(prefix + ": table must not have metrics");
        }
        if (!widget.groupBy().isEmpty()) {
            errors.add(prefix + ": table must not have groupBy");
        }
        if (widget.fields().isEmpty() || widget.fields().size() > MAX_FIELDS) {
            errors.add(prefix + ": table must have between 1 and " + MAX_FIELDS
                    + " fields, found " + widget.fields().size());
        }
    }
}
