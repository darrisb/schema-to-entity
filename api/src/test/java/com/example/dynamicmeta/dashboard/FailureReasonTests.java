package com.example.dynamicmeta.dashboard;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FailureReasonTests {

    @Test
    void recognisedErrorsMapToPlainLanguageReasons() {
        assertThat(FailureReason.from(List.of("w1: unknown column 'amount'")))
                .isEqualTo("The question needs a column this data does not have.");
        assertThat(FailureReason.from(List.of("w1: unknown entity billing:nope")))
                .isEqualTo("The question needs a table this data does not have.");
        assertThat(FailureReason.from(List.of(
                "avg cannot be combined across databases; use sum and count")))
                .isEqualTo("Averages cannot be combined across two databases yet; try a total or a count.");
        assertThat(FailureReason.from(List.of(
                "Date buckets are not supported across cross-source link chains")))
                .isEqualTo("Grouping by date across two databases is not supported yet.");
        assertThat(FailureReason.from(List.of("A link chain may have at most 3 links")))
                .isEqualTo("That needs more than 3 linked tables.");
    }

    @Test
    void unknownErrorsUseTheFallback() {
        assertThat(FailureReason.from(List.of(
                "w2: Unknown column 'line_total' for entity 'orders'")))
                .isEqualTo("The question needs a column this data does not have.");
        assertThat(FailureReason.from(List.of("w1: orders has no column 'regoin'")))
                .isEqualTo("The question needs a column this data does not have.");
        assertThat(FailureReason.from(List.of("something else went wrong")))
                .isEqualTo("I could not turn that question into a valid dashboard.");
    }
}
