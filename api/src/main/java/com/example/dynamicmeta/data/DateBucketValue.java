package com.example.dynamicmeta.data;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * RG-004: computes the first day of a {@link DateBucket} period in Java for
 * values read from a second database, where a cross-source related group's
 * bucket cannot run as SQL. {@link DataQueryService} applies this in its
 * step-2 lookup, before {@link CrossSourceGroupMerger} merges equal values.
 * <p>
 * Rows hold the ISO-8601 text {@code readValue} produced: a plain date
 * ({@code 2026-03-15}) for date columns, a local or offset date-time for
 * timestamps. Truncation uses the value's own calendar fields — never a zone
 * shift — matching how timestamps are read, and the result is formatted
 * exactly like the {@link DateBucketSql} path returns it: an ISO date string
 * ({@code 2026-03-01}), so a bucket looks the same whether the link stayed in
 * one database or crossed two. A value that is not date text passes through
 * unchanged, so unexpected driver output still merges by exact value instead
 * of failing the query.
 */
public final class DateBucketValue {

    private DateBucketValue() {
    }

    /** Returns the first day of {@code bucket} for a value, as ISO date text. */
    public static Object firstDay(DateBucket bucket, Object value) {
        if (bucket == null || value == null) {
            return value;
        }
        LocalDate day = toLocalDate(value);
        if (day == null) {
            return value;
        }
        return switch (bucket) {
            case DAY -> day.toString();
            case MONTH -> day.withDayOfMonth(1).toString();
            case QUARTER -> day.withMonth(((day.getMonthValue() - 1) / 3) * 3 + 1)
                    .withDayOfMonth(1).toString();
            case YEAR -> day.withDayOfYear(1).toString();
        };
    }

    /** Reads the date part of the text rows carry, without any zone shift. */
    private static LocalDate toLocalDate(Object value) {
        if (!(value instanceof String text)) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException notADate) {
            // timestamps read as date-time text instead
        }
        try {
            return LocalDateTime.parse(text).toLocalDate();
        } catch (DateTimeParseException notLocal) {
            // timestamps with a zone read as offset date-time text
        }
        try {
            return OffsetDateTime.parse(text).toLocalDate();
        } catch (DateTimeParseException notOffset) {
            return null;
        }
    }
}
