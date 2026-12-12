package com.example.dynamicmeta.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import com.example.dynamicmeta.connection.DatabaseType;

/**
 * Pure SQL builder for the read-only data API. It has no database access:
 * callers hand it an {@link EntityModel} and a {@link QuerySpec} and receive
 * a {@link SqlStatement} whose identifiers come from the entity and whose
 * values are always bind parameters.
 * <p>
 * Only SELECT and SELECT COUNT(*) are produced. The builder never generates
 * INSERT, UPDATE, DELETE or DDL. Column names in the query are resolved
 * against the entity's discovered columns (ignoring case) and an unknown
 * column is rejected with {@link IllegalArgumentException}; callers validate
 * first, so this is a defensive backstop.
 * <p>
 * Identifier quoting and paging syntax follow the database type:
 * <ul>
 *   <li>PostgreSQL, Oracle, H2: {@code "quoted"} identifiers; PostgreSQL and H2
 *       page with {@code LIMIT ? OFFSET ?}</li>
 *   <li>MySQL, MariaDB: {@code `quoted`} identifiers, {@code LIMIT ? OFFSET ?}</li>
 *   <li>SQL Server: {@code [quoted]} identifiers,
 *       {@code OFFSET ? ROWS FETCH NEXT ? ROWS ONLY}</li>
 *   <li>Oracle: {@code OFFSET ? ROWS FETCH NEXT ? ROWS ONLY}</li>
 * </ul>
 * Any quote character inside an identifier is doubled.
 */
public final class SelectBuilder {

    /**
     * LIKE escape character. '!' is used instead of backslash because backslash
     * means different things in string literals across databases (MySQL treats it
     * as an escape unless NO_BACKSLASH_ESCAPES is set), while '!' is plain text
     * everywhere, so one ESCAPE clause works for every supported database.
     */
    private static final char LIKE_ESCAPE = '!';

    /** Maximum bound keys per IN chunk of an internal cross-database filter (RF-004). */
    private static final int IN_CHUNK_SIZE = 500;

    private final DatabaseType databaseType;
    private final String catalog;
    private final String schema;

    /**
     * Creates a builder for one database namespace.
     *
     * @param databaseType dialect used for quoting and paging
     * @param catalog      discovered catalog, may be null; used for SQL Server
     *                     and MySQL when present
     * @param schema       discovered schema, may be null
     */
    public SelectBuilder(DatabaseType databaseType, String catalog, String schema) {
        this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
        this.catalog = catalog;
        this.schema = schema;
    }

    /** Creates a builder without a catalog. */
    public SelectBuilder(DatabaseType databaseType, String schema) {
        this(databaseType, null, schema);
    }

    /** Creates a builder for an unqualified table. */
    public SelectBuilder(DatabaseType databaseType) {
        this(databaseType, null, null);
    }

    /**
     * Builds the row SELECT for the entity and query.
     *
     * @param entity discovered table or view
     * @param query  validated query description
     * @return SQL and bind parameters in placeholder order
     * @throws IllegalArgumentException when a requested column is not on the entity
     */
    public SqlStatement select(EntityModel entity, QuerySpec query) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(query, "query");

        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ")
                .append(selectList(entity, query))
                .append(" FROM ")
                .append(qualifiedTable(entity));
        appendWhere(sql, entity, query, parameters);
        appendOrderBy(sql, entity, query);
        appendPaging(sql, query, parameters);
        return new SqlStatement(sql.toString(), parameters);
    }

    /**
     * Builds a {@code SELECT COUNT(*)} with the same WHERE clause and bind
     * parameters as {@link #select(EntityModel, QuerySpec)}. Sorting, field
     * selection and paging do not affect the count.
     *
     * @param entity discovered table or view
     * @param query  validated query description
     * @return SQL and bind parameters in placeholder order
     * @throws IllegalArgumentException when a requested column is not on the entity
     */
    public SqlStatement buildCount(EntityModel entity, QuerySpec query) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(query, "query");

        List<Object> parameters = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ")
                .append(qualifiedTable(entity));
        appendWhere(sql, entity, query, parameters);
        return new SqlStatement(sql.toString(), parameters);
    }

    /**
     * Builds an internal, schema-validated SELECT using bound IN values.
     */
    public SqlStatement selectIn(EntityModel entity, String column, List<?> values) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) {
            throw new IllegalArgumentException("IN values must not be empty");
        }
        String resolved = resolveColumn(entity, column);
        String placeholders = values.stream().map(value -> "?")
                .collect(Collectors.joining(", "));
        String sql = "SELECT " + entity.columns().stream()
                .map(ColumnModel::name).map(this::quote).collect(Collectors.joining(", "))
                + " FROM " + qualifiedTable(entity)
                + " WHERE " + quote(resolved) + " IN (" + placeholders + ")";
        return new SqlStatement(sql, new ArrayList<>(values));
    }

    /** Builds a distinct internal lookup selecting one column through another. */
    public SqlStatement selectDistinctIn(EntityModel entity, String selectedColumn,
                                         String filterColumn, List<?> values) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) {
            throw new IllegalArgumentException("IN values must not be empty");
        }
        String selected = resolveColumn(entity, selectedColumn);
        String filtered = resolveColumn(entity, filterColumn);
        String placeholders = values.stream().map(value -> "?")
                .collect(Collectors.joining(", "));
        String sql = "SELECT DISTINCT " + quote(selected)
                + " FROM " + qualifiedTable(entity)
                + " WHERE " + quote(filtered) + " IN (" + placeholders + ")";
        return new SqlStatement(sql, new ArrayList<>(values));
    }

    /**
     * RF-004: builds the internal distinct-key lookup that runs on the target
     * side of a cross-database related filter: {@code SELECT DISTINCT key
     * FROM target WHERE <conditions>} with the link's filters ANDed together
     * through the same {@link #condition} vocabulary normal filters use, so
     * every value binds exactly as it would on a base query. The conditions
     * read the target table directly — not through a {@code LEFT JOIN} — so
     * a {@code neq} keeps its plain {@code <>} meaning here, and callers cap
     * the rows. Identifiers come from the cached schema; this is a read-only
     * SELECT.
     */
    public SqlStatement selectMatchingKeys(EntityModel entity, String keyColumn,
                                           List<FilterCondition> conditions) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(conditions, "conditions");
        List<Object> parameters = new ArrayList<>();
        List<String> clauses = new ArrayList<>(conditions.size());
        for (FilterCondition condition : conditions) {
            clauses.add(condition(condition.reference(), condition.operator(),
                    condition.value(), parameters));
        }
        StringBuilder sql = new StringBuilder("SELECT DISTINCT ")
                .append(quote(resolveColumn(entity, keyColumn)))
                .append(" FROM ").append(qualifiedTable(entity));
        if (!clauses.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", clauses));
        }
        return new SqlStatement(sql.toString(), parameters);
    }

    /**
     * Builds the bounded distinct-value lookup used by schema summaries. Both
     * identifiers are resolved from the cached schema and the limit is bound,
     * so this remains an internal, read-only SELECT.
     */
    public SqlStatement selectDistinct(EntityModel entity, String column, int limit) {
        Objects.requireNonNull(entity, "entity");
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive");
        }
        String resolved = resolveColumn(entity, column);
        StringBuilder sql = new StringBuilder("SELECT DISTINCT ")
                .append(quote(resolved)).append(" FROM ").append(qualifiedTable(entity))
                .append(" ORDER BY ").append(quote(resolved));
        List<Object> parameters = new ArrayList<>();
        appendPaging(sql, limit, null, parameters);
        return new SqlStatement(sql.toString(), parameters);
    }

    private String selectList(EntityModel entity, QuerySpec query) {
        List<String> columns = query.fields().isEmpty()
                ? entity.columns().stream().map(ColumnModel::name).toList()
                : query.fields().stream().map(field -> resolveColumn(entity, field)).toList();
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("Entity '" + entity.name() + "' has no columns");
        }
        return columns.stream().map(this::quote).collect(Collectors.joining(", "));
    }

    private void appendWhere(StringBuilder sql, EntityModel entity, QuerySpec query,
                             List<Object> parameters) {
        appendWhere(sql, entity, query.equals(), query.notEquals(), query.contains(),
                query.nullChecks(), query.ranges(), parameters, null);
    }

    /**
     * Appends the AND-joined WHERE clause for the filter maps. When
     * {@code tableAlias} is given, every column reference is qualified with it
     * — an aggregate that joins a linked table needs {@code b.status}, not an
     * ambiguous {@code status}. A null alias qualifies nothing, so row-query
     * callers keep their SQL unchanged.
     */
    void appendWhere(StringBuilder sql, EntityModel entity,
                     Map<String, Object> equals, Map<String, Object> notEquals,
                     Map<String, String> contains, Map<String, Boolean> nullChecks,
                     List<QuerySpec.RangeFilter> ranges, List<Object> parameters,
                     String tableAlias) {
        appendWhere(sql, entity, equals, notEquals, contains, nullChecks, ranges, parameters,
                tableAlias, List.of());
    }

    /**
     * Same clause with the {@code joined} conditions of a related aggregate
     * filter (RF-003) added last: each names an already-qualified column of a
     * joined alias, so it reads through the same {@link #condition} vocabulary
     * as the base filters and binds its value the same way. The one
     * difference: a joined {@code neq} also matches rows whose
     * {@code LEFT JOIN} produced no related record, so those rows are
     * retained rather than dropped.
     */
    void appendWhere(StringBuilder sql, EntityModel entity,
                     Map<String, Object> equals, Map<String, Object> notEquals,
                     Map<String, String> contains, Map<String, Boolean> nullChecks,
                     List<QuerySpec.RangeFilter> ranges, List<Object> parameters,
                     String tableAlias, List<FilterCondition> joined) {
        String base = tableAlias == null ? "" : tableAlias + ".";
        List<String> clauses = new ArrayList<>();
        for (Map.Entry<String, Object> entry : equals.entrySet()) {
            clauses.add(condition(base + quote(resolveColumn(entity, entry.getKey())),
                    "eq", entry.getValue(), parameters));
        }
        for (Map.Entry<String, Object> entry : notEquals.entrySet()) {
            clauses.add(condition(base + quote(resolveColumn(entity, entry.getKey())),
                    "neq", entry.getValue(), parameters));
        }
        for (Map.Entry<String, String> entry : contains.entrySet()) {
            clauses.add(condition(base + quote(resolveColumn(entity, entry.getKey())),
                    "contains", entry.getValue(), parameters));
        }
        for (QuerySpec.RangeFilter range : ranges) {
            clauses.add(condition(base + quote(resolveColumn(entity, range.column())),
                    range.operator().name().toLowerCase(Locale.ROOT), range.value(), parameters));
        }
        for (Map.Entry<String, Boolean> entry : nullChecks.entrySet()) {
            clauses.add(condition(base + quote(resolveColumn(entity, entry.getKey())),
                    "isnull", entry.getValue(), parameters));
        }
        for (FilterCondition filter : joined) {
            String clause = condition(filter.reference(), filter.operator(), filter.value(),
                    parameters);
            if ("neq".equals(filter.operator())) {
                // The reference joins through a LEFT JOIN, so a row with no
                // matching related record has NULL here — and a row without a
                // related record is not one whose related value equals the
                // filtered one, so the neq must keep it. The wrapper reuses
                // the same vocabulary: the inner neq binds the value, the
                // isnull part binds nothing.
                clause = "(" + clause + " OR "
                        + condition(filter.reference(), "isnull", Boolean.TRUE, parameters) + ")";
            }
            clauses.add(clause);
        }
        if (!clauses.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", clauses));
        }
    }

    /**
     * Renders one filter condition on an already-qualified column reference
     * and binds its value: {@code eq} {@code =}, {@code neq} {@code <>}, the
     * four range comparisons, {@code contains} as the case-insensitive
     * {@code LIKE ... ESCAPE} pattern and {@code isnull} {@code IS NULL} or
     * {@code IS NOT NULL} (its Boolean picks which; it binds nothing). The
     * row-query clause above and the joined conditions of related aggregate
     * filters share this method, so an operator reads identically everywhere;
     * only the joined {@code neq} is extended above with an {@code OR ... IS
     * NULL} to keep rows whose {@code LEFT JOIN} missed. The internal
     * {@code in} operator (RF-004) binds its list of looked-up keys; no
     * request parameter can reach it, because the parsers' operator
     * vocabularies do not name it.
     */
    String condition(String reference, String operator, Object value, List<Object> parameters) {
        return switch (operator) {
            case "eq" -> bind(reference + " = ?", value, parameters);
            case "neq" -> bind(reference + " <> ?", value, parameters);
            case "gt" -> bind(reference + " > ?", value, parameters);
            case "gte" -> bind(reference + " >= ?", value, parameters);
            case "lt" -> bind(reference + " < ?", value, parameters);
            case "lte" -> bind(reference + " <= ?", value, parameters);
            case "contains" -> bind("LOWER(" + reference + ") LIKE LOWER(?) ESCAPE '"
                    + LIKE_ESCAPE + "'", "%" + escapeLike((String) value) + "%", parameters);
            case "isnull" -> reference + (Boolean.TRUE.equals(value) ? " IS NULL" : " IS NOT NULL");
            case "in" -> inCondition(reference, value, parameters);
            default -> throw new IllegalArgumentException("Unknown filter operator '" + operator + "'");
        };
    }

    /**
     * RF-004: one internal IN condition binding every looked-up key: chunks
     * of at most {@value #IN_CHUNK_SIZE} placeholders OR-ed together inside
     * one parenthesised condition, so the whole key set ANDs into the rest
     * of the WHERE clause as a single predicate however many chunks the
     * driver's parameter limit forces.
     */
    private String inCondition(String reference, Object value, List<Object> parameters) {
        if (!(value instanceof List<?> keys) || keys.isEmpty()) {
            throw new IllegalArgumentException("IN filter needs at least one bound value");
        }
        List<String> chunks = new ArrayList<>();
        for (int from = 0; from < keys.size(); from += IN_CHUNK_SIZE) {
            List<?> chunk = keys.subList(from, Math.min(from + IN_CHUNK_SIZE, keys.size()));
            StringBuilder clause = new StringBuilder(reference).append(" IN (");
            for (int i = 0; i < chunk.size(); i++) {
                clause.append(i == 0 ? "?" : ", ?");
                parameters.add(chunk.get(i));
            }
            chunks.add(clause.append(')').toString());
        }
        return chunks.size() == 1 ? chunks.getFirst()
                : "(" + String.join(" OR ", chunks) + ")";
    }

    private static String bind(String clause, Object value, List<Object> parameters) {
        parameters.add(value);
        return clause;
    }

    private void appendOrderBy(StringBuilder sql, EntityModel entity, QuerySpec query) {
        List<QuerySpec.Sort> sorts = query.sorts();
        if (!sorts.isEmpty()) {
            sql.append(" ORDER BY ");
            for (int i = 0; i < sorts.size(); i++) {
                QuerySpec.Sort sort = sorts.get(i);
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append(quote(resolveColumn(entity, sort.column())))
                        .append(sort.effectiveDirection() == QuerySpec.Direction.DESC
                                ? " DESC" : " ASC");
            }
            return;
        }
        // SQL Server requires an ORDER BY before OFFSET/FETCH. Without a
        // caller sort there is no stable ordering to use, so a constant one
        // keeps the paging clause valid.
        if (databaseType == DatabaseType.SQLSERVER && query.hasPaging()) {
            sql.append(" ORDER BY (SELECT NULL)");
        }
    }

    private void appendPaging(StringBuilder sql, QuerySpec query, List<Object> parameters) {
        appendPaging(sql, query.limit(), query.offset(), parameters);
    }

    void appendPaging(StringBuilder sql, Integer limit, Integer offset,
                      List<Object> parameters) {
        if (limit == null && offset == null) {
            return;
        }
        if (databaseType == DatabaseType.SQLSERVER || databaseType == DatabaseType.ORACLE) {
            if (offset != null && limit != null) {
                sql.append(" OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");
                parameters.add(offset);
                parameters.add(limit);
            } else if (offset != null) {
                sql.append(" OFFSET ? ROWS");
                parameters.add(offset);
            } else {
                sql.append(" OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY");
                parameters.add(limit);
            }
            return;
        }
        if (limit != null) {
            sql.append(" LIMIT ?");
            parameters.add(limit);
        } else if (offset != null && isMySqlFamily()) {
            // MySQL and MariaDB only allow OFFSET together with LIMIT; use the
            // documented maximum BIGINT idiom when no limit was requested.
            sql.append(" LIMIT 18446744073709551615");
        }
        if (offset != null) {
            sql.append(" OFFSET ?");
            parameters.add(offset);
        }
    }

    String qualifiedTable(EntityModel entity) {
        List<String> parts = new ArrayList<>(3);
        if (includesCatalog() && isNotBlank(catalog)) {
            parts.add(quote(catalog));
        }
        if (isNotBlank(schema)) {
            parts.add(quote(schema));
        }
        parts.add(quote(entity.name()));
        return String.join(".", parts);
    }

    private boolean includesCatalog() {
        // MySQL and MariaDB keep each database as a catalog (schema is null), so the
        // catalog is what points the query at the source's configured database.
        return databaseType == DatabaseType.SQLSERVER || databaseType == DatabaseType.MYSQL
                || databaseType == DatabaseType.MARIADB;
    }

    private boolean isMySqlFamily() {
        return databaseType == DatabaseType.MYSQL || databaseType == DatabaseType.MARIADB;
    }

    String quote(String identifier) {
        Objects.requireNonNull(identifier, "identifier");
        return switch (databaseType) {
            case MYSQL, MARIADB -> "`" + identifier.replace("`", "``") + "`";
            case SQLSERVER -> "[" + identifier.replace("]", "]]") + "]";
            case POSTGRESQL, ORACLE, H2 -> "\"" + identifier.replace("\"", "\"\"") + "\"";
        };
    }

    /**
     * Resolves a caller-supplied column name to the discovered column name,
     * ignoring case so quoted identifiers keep the database's own spelling.
     */
    String resolveColumn(EntityModel entity, String requested) {
        if (requested != null) {
            for (ColumnModel column : entity.columns()) {
                if (column.name().equalsIgnoreCase(requested)) {
                    return column.name();
                }
            }
        }
        throw new IllegalArgumentException(
                "Unknown column '" + requested + "' for entity '" + entity.name() + "'");
    }

    /** Escapes the LIKE wildcards and the escape character itself. */
    private static String escapeLike(String value) {
        Objects.requireNonNull(value, "contains value");
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == LIKE_ESCAPE || c == '%' || c == '_') {
                escaped.append(LIKE_ESCAPE);
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    /**
     * One filter condition on an already-quoted column reference (for example
     * {@code j1."status"} or a plain {@code "region"}), carrying the
     * lower-cased filter operator and the converted value — a list of looked-up
     * keys for the internal {@code in} operator (RF-004). The aggregate
     * builder's joined list and the cross-database key lookup append these
     * through the same {@link #condition} vocabulary as every other filter.
     */
    record FilterCondition(String reference, String operator, Object value) {
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
