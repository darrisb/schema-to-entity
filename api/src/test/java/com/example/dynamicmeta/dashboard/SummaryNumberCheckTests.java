package com.example.dynamicmeta.dashboard;

import java.math.BigDecimal;
import java.util.List;

import com.example.dynamicmeta.dashboard.WidgetFacts.Fact;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The summary number check: which figures a business sentence may keep.
 * Money rounded to millions is backed, percents match percent facts, years
 * and days of month come from fact labels, invented figures are rejected, and
 * digits that are part of a word are not read as numbers at all.
 */
class SummaryNumberCheckTests {

    private static Fact fact(String name, String label, String value) {
        return new Fact(name, label, new BigDecimal(value));
    }

    @Test
    void moneyInMillionsIsBackedByTheMillionScale() {
        List<Fact> facts = List.of(fact("sum_amount_total", null, "8420000.00"));
        assertThat(SummaryNumberCheck.unbackedNumbers("Total revenue was $8.42M.", facts))
                .isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Total revenue was 8.42 million.", facts))
                .isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Total revenue was $8,420,000.", facts))
                .isEmpty();
        // rounding to one decimal of the millions value stays inside 1%
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was about 8.4M.", facts))
                .isEmpty();
    }

    @Test
    void scalingIsAppliedOnlyToNumbersThatWriteIt() {
        List<Fact> money = List.of(fact("sum_amount_total", null, "8420000.00"));
        // the forms that state their scale stay backed
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was 8,420k.", money)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was 8.42 million.", money))
                .isEmpty();
        // a written scale that does not fit the fact is still rejected
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was 8 billion.", money))
                .containsExactly("8");
        // an unscaled number compares against the fact value only, never a
        // scaled-down reading of it
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was 8.42.", money))
                .containsExactly("8.42");
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue was 8,420.", money))
                .containsExactly("8,420");
    }

    @Test
    void aPlainNumberDoesNotReadAThousandSizedFactAsItsOwn() {
        List<Fact> counts = List.of(fact("count_total", null, "2000"));
        assertThat(SummaryNumberCheck.unbackedNumbers("There were 2 sales.", counts))
                .containsExactly("2");
        assertThat(SummaryNumberCheck.unbackedNumbers("There were 2 thousand sales.", counts))
                .isEmpty();
    }

    @Test
    void percentsMatchPercentPointFacts() {
        List<Fact> facts = List.of(fact("sum_amount_top_share_pct", null, "56.0"),
                fact("sum_amount_total", null, "8420000.00"));
        assertThat(SummaryNumberCheck.unbackedNumbers("Sales hold 56% of revenue.", facts))
                .isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Sales hold 47% of revenue.", facts))
                .containsExactly("47");
    }

    @Test
    void yearsAndDaysFromFactLabelsAreBacked() {
        List<Fact> monthly = List.of(fact("sum_amount_highest", "Mar 2026", "8420000"));
        assertThat(SummaryNumberCheck.unbackedNumbers("March 2026 was the best month.", monthly))
                .isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("March 2019 was the best month.", monthly))
                .containsExactly("2019");

        List<Fact> dated = List.of(fact("sum_amount_highest", "2026-03-15", "120"));
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue peaked on the 15th.", dated))
                .isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue peaked on the 16th.", dated))
                .containsExactly("16");
    }

    @Test
    void inventedNumbersAreRejected() {
        List<Fact> facts = List.of(fact("sum_amount_total", null, "8420000.00"),
                fact("count_total", null, "1200"));
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "Revenue reached $9.1M across 3,500 invoices.", facts))
                .containsExactly("9.1", "3,500");
    }

    @Test
    void commaAndDecimalFormsParseAsOneNumber() {
        List<Fact> facts = List.of(fact("avg_amount", null, "1234.567"));
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "The average order is $1,234.50.", facts)).isEmpty();
    }

    @Test
    void signedFactsBackTheirMagnitude() {
        List<Fact> facts = List.of(fact("sum_amount_biggest_decrease", "Mar 2026", "-30"));
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue fell by 30.", facts)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue fell by -30.", facts)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Revenue fell by 45.", facts))
                .containsExactly("45");
    }

    @Test
    void roundingToTheWrittenPrecisionIsBacked() {
        List<Fact> facts = List.of(fact("sum_amount_total", null, "18368749.06"),
                fact("sum_amount_highest", "Dec 2025", "1987654.32"),
                fact("sum_amount_change_pct", null, "12.4"));
        // two significant digits is more than 1% away but is honest rounding
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "Gross sales were $18M, peaking near $2.0M; growth was 12%.", facts)).isEmpty();
        // a rounding that the fact does not round to is still rejected
        assertThat(SummaryNumberCheck.unbackedNumbers("Gross sales were $19M.", facts))
                .containsExactly("19");
        assertThat(SummaryNumberCheck.unbackedNumbers("Growth was 13%.", facts))
                .containsExactly("13");
    }

    @Test
    void yearsFromTheQuestionContextAreBacked() {
        List<Fact> total = List.of(fact("sum_line_total", null, "18368749.06"));
        List<String> context = List.of("Gross sales by month, 2025", "2025-01-01", "2026-01-01");
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "Gross sales in 2025 reached $18.4M.", total, context)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "Gross sales in 2025 reached $18.4M.", total)).containsExactly("2025");
        assertThat(SummaryNumberCheck.unbackedNumbers(
                "Gross sales in 2019 reached $18.4M.", total, context)).containsExactly("2019");
    }

    @Test
    void zeroNeedsAZeroFact() {
        List<Fact> facts = List.of(fact("count_total", null, "0"));
        assertThat(SummaryNumberCheck.unbackedNumbers("There were 0 sales.", facts)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("There were 1 sales.", facts))
                .containsExactly("1");
    }

    @Test
    void digitsInsideWordsAreNotReadAsNumbers() {
        List<Fact> facts = List.of(fact("count_total", "Q1 2026", "7"));
        assertThat(SummaryNumberCheck.unbackedNumbers("Q1 was quiet on w1.", facts)).isEmpty();
        assertThat(SummaryNumberCheck.unbackedNumbers("Version 1.2.3 looks fine.", List.of()))
                .isEmpty();
    }

    @Test
    void textsWithoutNumbersAlwaysPass() {
        assertThat(SummaryNumberCheck.allNumbersBacked("Revenue kept rising all spring.",
                List.of())).isTrue();
        assertThat(SummaryNumberCheck.allNumbersBacked(null,
                List.of(fact("value", null, "1")))).isTrue();
        assertThat(SummaryNumberCheck.allNumbersBacked("Revenue doubled.",
                List.of(fact("sum_amount_total", null, "8420000")))).isTrue();
    }
}
