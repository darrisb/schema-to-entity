package com.example.dynamicmeta.data;

/**
 * Fixed set of date buckets an aggregate group may name, for example
 * {@code group=created_at:month}. Callers can only choose one of these four
 * values; the bucket text is never placed into SQL directly.
 */
public enum DateBucket {

    DAY,
    MONTH,
    QUARTER,
    YEAR;

    /**
     * Parses a caller-supplied bucket name, ignoring case.
     *
     * @throws IllegalArgumentException for any text other than a bucket name
     */
    public static DateBucket parse(String value) {
        for (DateBucket bucket : values()) {
            if (bucket.name().equalsIgnoreCase(value)) {
                return bucket;
            }
        }
        throw new IllegalArgumentException(
                "Unknown date bucket '" + value + "'; use day, month, quarter or year");
    }
}
