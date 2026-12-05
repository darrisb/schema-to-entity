package com.example.dynamicmeta.data;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RG-004: the Java-side bucket used when a cross-source related group follows
 * a link into another database, so the second-step lookup merges what a SQL
 * bucket would have grouped.
 */
class DateBucketValueTests {

    @Test
    void everyBucketReturnsTheFirstDayOfItsPeriod() {
        assertThat(DateBucketValue.firstDay(DateBucket.DAY, "2026-03-15"))
                .isEqualTo("2026-03-15");
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, "2026-03-15"))
                .isEqualTo("2026-03-01");
        assertThat(DateBucketValue.firstDay(DateBucket.QUARTER, "2026-03-31"))
                .isEqualTo("2026-01-01");
        assertThat(DateBucketValue.firstDay(DateBucket.QUARTER, "2026-04-01"))
                .isEqualTo("2026-04-01");
        assertThat(DateBucketValue.firstDay(DateBucket.YEAR, "2026-12-31"))
                .isEqualTo("2026-01-01");
    }

    @Test
    void timestampTextIsTruncatedFromItsOwnCalendarWithoutZoneShift() {
        assertThat(DateBucketValue.firstDay(DateBucket.DAY, "2026-03-15T23:59:59"))
                .isEqualTo("2026-03-15");
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, "2026-03-15T10:30:00"))
                .isEqualTo("2026-03-01");
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, "2026-01-01T00:30:00+02:00"))
                .isEqualTo("2026-01-01");
        // The readValue fallback renders instants; the date part is what counts.
        assertThat(DateBucketValue.firstDay(DateBucket.YEAR, "2026-03-15T10:30:00Z"))
                .isEqualTo("2026-01-01");
    }

    @Test
    void nullAndUnparsableValuesPassThroughUnchanged() {
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, null)).isNull();
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, "east")).isEqualTo("east");
        assertThat(DateBucketValue.firstDay(DateBucket.MONTH, 42L)).isEqualTo(42L);
    }
}
