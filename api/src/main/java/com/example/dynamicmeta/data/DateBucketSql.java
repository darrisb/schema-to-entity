package com.example.dynamicmeta.data;

import com.example.dynamicmeta.connection.DatabaseType;

import java.util.Locale;
import java.util.Objects;

/**
 * Renders the SQL expression that truncates a date or timestamp column to the
 * first day of a {@link DateBucket} period. Each database uses its own native
 * date function; the templates are fixed, so the only variable text is the
 * already-quoted column identifier supplied by the caller. No caller-supplied
 * string ever reaches these expressions directly.
 */
public final class DateBucketSql {

    private DateBucketSql() {
    }

    /**
     * Builds the bucket expression for one database and bucket.
     *
     * @param type          dialect of the target database
     * @param quotedColumn  column identifier, already quoted by
     *                      {@link SelectBuilder#quote(String)}
     * @param bucket        fixed period to truncate to
     * @return SQL expression yielding the first day of the period as a date
     */
    public static String expression(DatabaseType type, String quotedColumn, DateBucket bucket) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(quotedColumn, "quotedColumn");
        Objects.requireNonNull(bucket, "bucket");
        return switch (type) {
            case POSTGRESQL, H2 -> "CAST(DATE_TRUNC('"
                    + bucket.name().toLowerCase(Locale.ROOT) + "', " + quotedColumn + ") AS DATE)";
            case MYSQL, MARIADB -> switch (bucket) {
                case DAY -> "DATE(" + quotedColumn + ")";
                case MONTH -> "CAST(DATE_FORMAT(" + quotedColumn + ", '%Y-%m-01') AS DATE)";
                case QUARTER -> "MAKEDATE(YEAR(" + quotedColumn + "), 1) + INTERVAL (QUARTER("
                        + quotedColumn + ") - 1) QUARTER";
                case YEAR -> "MAKEDATE(YEAR(" + quotedColumn + "), 1)";
            };
            case SQLSERVER -> switch (bucket) {
                case DAY -> "CAST(" + quotedColumn + " AS DATE)";
                case MONTH -> "DATEFROMPARTS(YEAR(" + quotedColumn + "), MONTH("
                        + quotedColumn + "), 1)";
                case QUARTER -> "DATEFROMPARTS(YEAR(" + quotedColumn + "), (DATEPART(QUARTER, "
                        + quotedColumn + ") - 1) * 3 + 1, 1)";
                case YEAR -> "DATEFROMPARTS(YEAR(" + quotedColumn + "), 1, 1)";
            };
            case ORACLE -> switch (bucket) {
                case DAY -> "TRUNC(" + quotedColumn + ")";
                case MONTH -> "TRUNC(" + quotedColumn + ", 'MM')";
                case QUARTER -> "TRUNC(" + quotedColumn + ", 'Q')";
                case YEAR -> "TRUNC(" + quotedColumn + ", 'YYYY')";
            };
        };
    }
}
