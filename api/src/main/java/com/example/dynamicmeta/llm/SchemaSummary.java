package com.example.dynamicmeta.llm;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.example.dynamicmeta.SchemaToEntityProperties;
import com.example.dynamicmeta.connection.ConnectionException;
import com.example.dynamicmeta.connection.DatabaseType;
import com.example.dynamicmeta.data.ColumnCategory;
import com.example.dynamicmeta.data.ColumnModel;
import com.example.dynamicmeta.data.EntityModel;
import com.example.dynamicmeta.data.SchemaCache;
import com.example.dynamicmeta.data.SelectBuilder;
import com.example.dynamicmeta.data.SourceRegistry;
import com.example.dynamicmeta.data.SourceSchema;
import com.example.dynamicmeta.data.SqlStatement;
import com.example.dynamicmeta.graph.GraphColumn;
import com.example.dynamicmeta.graph.GraphEntity;
import com.example.dynamicmeta.graph.GraphIds;
import com.example.dynamicmeta.graph.GraphRelationship;
import com.example.dynamicmeta.graph.OverlayApplier;
import com.example.dynamicmeta.graph.OverlayStore;
import com.example.dynamicmeta.graph.SchemaGraph;
import com.example.dynamicmeta.graph.SchemaGraphBuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Builds the compact, read-only schema description exposed under /api/llm. */
public final class SchemaSummary {

    private static final int MAX_VALUES = 20;
    /** Target columns named per outgoing link, so summaries stay compact. */
    private static final int MAX_LINKED_COLUMNS = 6;
    private static final Logger log = LoggerFactory.getLogger(SchemaSummary.class);

    private final SchemaGraphBuilder graphBuilder;
    private final OverlayStore overlayStore;
    private final SchemaCache schemaCache;
    private final SourceRegistry registry;
    private final Duration queryTimeout;
    private final Map<String, SourceValueCache> valueCache = new ConcurrentHashMap<>();

    public SchemaSummary(SchemaGraphBuilder graphBuilder, OverlayStore overlayStore,
                         SchemaCache schemaCache, SourceRegistry registry,
                         SchemaToEntityProperties properties) {
        this.graphBuilder = Objects.requireNonNull(graphBuilder, "graphBuilder");
        this.overlayStore = Objects.requireNonNull(overlayStore, "overlayStore");
        this.schemaCache = Objects.requireNonNull(schemaCache, "schemaCache");
        this.registry = Objects.requireNonNull(registry, "registry");
        Duration configured = Objects.requireNonNull(properties, "properties").getQueryTimeout();
        this.queryTimeout = configured == null ? Duration.ZERO : configured;
    }

    public Document summarize(Set<String> sources, boolean includeValues) {
        return summarizeGraph(sources, includeValues).document();
    }

    /**
     * Renders the dashboard-only form of the summary. Unlike the public
     * document returned by {@code /api/llm/schema}, this form may show
     * proposed links so the dashboard model can ask the user to confirm one.
     */
    public String dashboardText(Set<String> sources, boolean includeValues) {
        SummaryGraph summary = summarizeGraph(sources, includeValues);
        return text(summary.document(), summary.proposedLinks());
    }

    private SummaryGraph summarizeGraph(Set<String> sources, boolean includeValues) {
        if (sources != null) {
            for (String source : sources) {
                if (!graphBuilder.sourceNames().contains(source)) {
                    throw new com.example.dynamicmeta.data.SourceNotFoundException(source);
                }
            }
        }
        SchemaGraph graph = OverlayApplier.apply(graphBuilder.build(sources),
                overlayStore.overlay(), false);
        List<Entity> entities = new ArrayList<>();
        Map<String, List<String>> proposedLinks = new java.util.HashMap<>();
        for (GraphEntity entity : graph.entities()) {
            List<Column> columns = new ArrayList<>();
            for (GraphColumn column : entity.columns()) {
                List<String> values = includeValues && column.category() == ColumnCategory.TEXT
                        ? values(entity, column) : List.of();
                columns.add(new Column(column.name(), column.category().name(),
                        column.label(), column.description(), values));
            }
            List<String> links = links(entity, graph);
            entities.add(new Entity(entity.id(), entity.kind(), entity.keyColumns(),
                    entity.label(), entity.description(), columns, links));
            proposedLinks.put(entity.id(), proposedLinks(entity, graph));
        }
        entities.sort(Comparator.comparing(Entity::id));
        return new SummaryGraph(new Document(entities), proposedLinks);
    }

    public String text(Document document) {
        return text(document, Map.of());
    }

    private String text(Document document, Map<String, List<String>> proposedLinks) {
        StringBuilder text = new StringBuilder();
        for (Entity entity : document.entities()) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(entity.id()).append(" (").append(entity.kind());
            if (!entity.keyColumns().isEmpty()) {
                text.append(", key ").append(String.join(",", entity.keyColumns()));
            }
            text.append(')');
            String description = display(entity.label(), entity.description());
            if (description != null) {
                text.append(" - ").append(description);
            }
            text.append("\ncolumns: ");
            for (int i = 0; i < entity.columns().size(); i++) {
                if (i > 0) text.append(", ");
                Column column = entity.columns().get(i);
                text.append(column.name()).append(' ').append(column.type());
                String columnDescription = display(column.label(), column.description());
                if (columnDescription != null) text.append(" (").append(columnDescription).append(')');
                if (!column.values().isEmpty()) {
                    text.append(" [values: ").append(String.join(" | ", column.values())).append(']');
                }
            }
            if (!entity.links().isEmpty()) {
                text.append("\nlinks: ").append(String.join(", ", entity.links()));
            }
            List<String> proposed = proposedLinks.getOrDefault(entity.id(), List.of());
            if (!proposed.isEmpty()) {
                text.append("\nproposed links (need confirmation): ")
                        .append(String.join(", ", proposed));
            }
            text.append('\n');
        }
        return text.toString();
    }

    private static List<String> proposedLinks(GraphEntity entity, SchemaGraph graph) {
        String prefix = entity.id() + ".";
        List<String> links = new ArrayList<>();
        for (GraphRelationship relationship : graph.relationships()) {
            if (!GraphRelationship.PROPOSED.equals(relationship.status())
                    || !relationship.from().startsWith(prefix)) continue;
            GraphIds.ColumnId target = GraphIds.parseColumnId(relationship.to());
            links.add(shortColumn(relationship.from()) + " -> "
                    + entityId(target));
        }
        links.sort(String::compareTo);
        return List.copyOf(links);
    }

    private static String entityId(GraphIds.ColumnId column) {
        return GraphIds.entityId(column.source(), column.entity());
    }

    private List<String> values(GraphEntity graphEntity, GraphColumn graphColumn) {
        SchemaCache.SchemaSnapshot snapshot = schemaCache.snapshot(graphEntity.source());
        EntityModel entity = snapshot.schema().entity(graphEntity.name());
        ColumnModel column = entity.columns().stream()
                .filter(candidate -> candidate.name().equalsIgnoreCase(graphColumn.name()))
                .findFirst().orElseThrow();
        if (isLargeObjectText(column.type())) return List.of();

        SourceValueCache sourceCache = valueCache.compute(graphEntity.source(), (source, current) ->
                current != null && current.generation() == snapshot.generation()
                        ? current : new SourceValueCache(snapshot.generation(), new ConcurrentHashMap<>()));
        ColumnKey key = new ColumnKey(graphEntity.name(), graphColumn.name());
        List<String> cached = sourceCache.values().get(key);
        if (cached != null) return cached;
        try {
            List<String> loaded = readValues(snapshot.schema(), graphEntity, column);
            List<String> raced = sourceCache.values().putIfAbsent(key, loaded);
            return raced == null ? loaded : raced;
        } catch (SQLException | ConnectionException exception) {
            log.warn("Distinct value lookup failed for source '{}', entity '{}', column '{}'; values omitted",
                    graphEntity.source(), graphEntity.name(), graphColumn.name());
            return List.of();
        }
    }

    private List<String> readValues(SourceSchema schema, GraphEntity graphEntity,
                                    ColumnModel column) throws SQLException {
        EntityModel entity = schema.entity(graphEntity.name());
        DatabaseType type = DatabaseType.fromId(schema.databaseType());
        if (type == null) throw new IllegalArgumentException("Unsupported database type");
        SqlStatement select = new SelectBuilder(type, schema.catalog(), schema.schema())
                .selectDistinct(entity, column.name(), MAX_VALUES + 1);
        List<String> values = new ArrayList<>();
        try (Connection connection = registry.get(graphEntity.source()).getConnection();
             PreparedStatement statement = connection.prepareStatement(select.sql())) {
            for (int i = 0; i < select.parameters().size(); i++) {
                statement.setObject(i + 1, select.parameters().get(i));
            }
            statement.setMaxRows(MAX_VALUES + 1);
            statement.setQueryTimeout(timeoutSeconds());
            try (ResultSet result = statement.executeQuery()) {
                int rows = 0;
                while (result.next()) {
                    rows++;
                    if (rows > MAX_VALUES) return List.of();
                    Object value = result.getObject(1);
                    if (value != null) values.add(String.valueOf(value));
                }
            }
        }
        values.sort(String::compareTo);
        return List.copyOf(values);
    }

    static boolean isLargeObjectText(String type) {
        if (type == null) return false;
        String normalized = type.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("clob") || normalized.contains("text")
                || normalized.contains("long") || normalized.contains("memo")
                || normalized.contains("large object");
    }

    private int timeoutSeconds() {
        return queryTimeout.isZero() || queryTimeout.isNegative() ? 0
                : (int) Math.max(1L, Math.ceilDiv(queryTimeout.toMillis(), 1000L));
    }

    /**
     * The usable links of one entity, from declared and confirmed
     * relationships only (proposed and rejected ones are invisible here, as
     * everywhere). An outgoing link — the one a related aggregate group can
     * follow with {@code fk_column->target_column} — names the target entity
     * and up to {@value #MAX_LINKED_COLUMNS} of its columns, so the reader
     * sees what can be grouped by there:
     * {@code department_id -> operations:departments (id, name)}. An
     * incoming link keeps its plain {@code column <- other.entity.column}
     * form; it points at this entity and follows no group.
     */
    private static List<String> links(GraphEntity entity, SchemaGraph graph) {
        List<String> links = new ArrayList<>();
        String prefix = entity.id() + ".";
        for (GraphRelationship relationship : graph.relationships()) {
            if (!GraphRelationship.DECLARED.equals(relationship.status())
                    && !GraphRelationship.CONFIRMED.equals(relationship.status())) continue;
            if (relationship.to().startsWith(prefix)) {
                links.add(shortColumn(relationship.to()) + " <- " + relationship.from());
            } else if (relationship.from().startsWith(prefix)) {
                links.add(shortColumn(relationship.from()) + " -> "
                        + outgoingLink(relationship.to(), graph));
            }
        }
        links.sort(String::compareTo);
        return List.copyOf(links);
    }

    /** The target entity of an outgoing link plus its first columns. */
    private static String outgoingLink(String targetColumnId, SchemaGraph graph) {
        GraphIds.ColumnId target = GraphIds.parseColumnId(targetColumnId);
        String entityId = GraphIds.entityId(target.source(), target.entity());
        List<String> columns = graph.entities().stream()
                .filter(candidate -> candidate.id().equals(entityId))
                .findFirst().map(candidate -> candidate.columns().stream()
                        .map(column -> column.name().toLowerCase(java.util.Locale.ROOT))
                        .toList())
                .orElse(List.of());
        if (columns.isEmpty()) {
            return entityId;
        }
        int kept = Math.min(columns.size(), MAX_LINKED_COLUMNS);
        String names = String.join(", ", columns.subList(0, kept))
                + (columns.size() > kept ? ", ..." : "");
        return entityId + " (" + names + ")";
    }

    private static String shortColumn(String id) {
        return id.substring(id.lastIndexOf('.') + 1);
    }

    private static String display(String label, String description) {
        if (label == null) return description;
        return description == null ? label : label + ": " + description;
    }

    public record Document(List<Entity> entities) {
        public Document { entities = List.copyOf(entities); }
    }

    private record SummaryGraph(Document document, Map<String, List<String>> proposedLinks) {
        private SummaryGraph {
            proposedLinks = Map.copyOf(proposedLinks);
        }
    }

    public record Entity(String id, String kind, List<String> keyColumns, String label,
                         String description, List<Column> columns, List<String> links) {
        public Entity { keyColumns = List.copyOf(keyColumns); columns = List.copyOf(columns); links = List.copyOf(links); }
    }

    public record Column(String name, String type, String label, String description,
                         List<String> values) {
        public Column { values = List.copyOf(values); }
    }

    private record ColumnKey(String entity, String column) { }

    private record SourceValueCache(long generation, Map<ColumnKey, List<String>> values) { }
}
