package com.example.dynamicmeta.dashboard;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.example.dynamicmeta.dashboard.WidgetFacts.Fact;

/**
 * SM-003: checks every number a generated summary mentions against the
 * widget's facts. A summary survives only when every number it contains is
 * backed, which means one of:
 * <ul>
 *   <li>within 1% of a fact value (the sign is ignored, so a fact of
 *       {@code -30} backs "fell by 30");</li>
 *   <li>within 1% of a fact value expressed in thousands, millions or
 *       billions — but only when the text itself carries that scale marker,
 *       so "$8.4M" or "8.4 million" backs a fact of 8,420,000 while a bare
 *       "8.42" does not;</li>
 *   <li>equal to a year (1000-9999) or a day of month (1-31) appearing as a
 *       digit group in a fact label, such as 2026 in "Mar 2026" or 15 in
 *       "2026-03-15".</li>
 * </ul>
 * Numbers are read out of their prose forms first — {@code $1.2M},
 * {@code 1.2 million}, {@code 34%}, {@code 2,100,000}, {@code 1,234.5} — so
 * the currency sign, thousands separators, a scale word and a percent sign
 * never confuse the check. Percentages compare as written, because the facts
 * already store them as percent points. Digits glued to letters ({@code Q1},
 * {@code w1}, {@code 1.2.3} mid-sequence) are not read as numbers at all:
 * they are part of a word or an identifier, not a figure a reader would
 * quote.
 */
public final class SummaryNumberCheck {

    /** A figure with optional sign, thousands groups and decimal part. */
    private static final Pattern NUMBER = Pattern.compile("[-+]?\\d+(?:,\\d{3})*(?:\\.\\d+)?");
    private static final Pattern LABEL_DIGITS = Pattern.compile("\\d+");
    private static final BigDecimal ONE_PERCENT = new BigDecimal("0.01");
    /**
     * A scale marker written right after a figure: {@code 3k}, {@code 8.4M},
     * {@code 2 billion}. One optional space is allowed; a word character
     * right after the marker keeps abbreviations out of other words, so
     * "2m" carries a scale but "2 months" does not.
     */
    private static final Pattern SCALE_SUFFIX = Pattern.compile(
            "^\\s?(?:thousands?|millions?|billions?|[kmb])(?!\\w)",
            Pattern.CASE_INSENSITIVE);

    private SummaryNumberCheck() {
    }

    /** The numbers of {@code text} that no fact backs, in reading order. */
    public static List<String> unbackedNumbers(String text, List<Fact> facts) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> unbacked = new ArrayList<>();
        Set<Integer> labelYearsAndDays = labelYearsAndDays(facts);
        Matcher matcher = NUMBER.matcher(text);
        while (matcher.find()) {
            if (gluedToAWord(text, matcher.start(), matcher.end())) {
                continue;
            }
            BigDecimal number = parse(matcher.group());
            if (number != null && !isBacked(number, scaleShift(text, matcher.end()),
                    facts, labelYearsAndDays)) {
                unbacked.add(matcher.group());
            }
        }
        return List.copyOf(unbacked);
    }

    /** True when every number the text mentions is backed by the facts. */
    public static boolean allNumbersBacked(String text, List<Fact> facts) {
        return unbackedNumbers(text, facts).isEmpty();
    }

    /**
     * The fact expressed by the shift the text carries: an unscaled figure
     * compares against fact values as they are, a "k"/"thousand" figure
     * against values divided by a thousand, "M"/"million" by a million and
     * "B"/"billion" by a billion.
     */
    private static boolean isBacked(BigDecimal number, int shift, List<Fact> facts,
                                    Set<Integer> labelYearsAndDays) {
        for (Fact fact : facts) {
            BigDecimal value = fact.value();
            if (value != null && closeTo(number, value.movePointLeft(shift))) {
                return true;
            }
        }
        return equalsLabelNumber(number, labelYearsAndDays);
    }

    /**
     * The decimal shift of the scale marker written right after the figure:
     * 3 for k or thousand, 6 for M or million, 9 for B or billion, 0 when the
     * text states no scale and the number stands on its own.
     */
    private static int scaleShift(String text, int end) {
        Matcher marker = SCALE_SUFFIX.matcher(text.substring(end));
        if (!marker.find()) {
            return 0;
        }
        return switch (Character.toLowerCase(marker.group().trim().charAt(0))) {
            case 'k', 't' -> 3;
            case 'm' -> 6;
            case 'b' -> 9;
            default -> 0;
        };
    }

    /** Within one percent of the expressed fact value, ignoring the sign. */
    private static boolean closeTo(BigDecimal number, BigDecimal expressed) {
        BigDecimal amount = expressed.abs();
        return number.abs().subtract(amount).abs()
                .compareTo(amount.multiply(ONE_PERCENT)) <= 0;
    }

    /** An exact year or day of month as it appears in one of the fact labels. */
    private static boolean equalsLabelNumber(BigDecimal number, Set<Integer> labelYearsAndDays) {
        BigDecimal whole = number.stripTrailingZeros();
        if (whole.scale() > 0) {
            return false;
        }
        try {
            return labelYearsAndDays.contains(whole.intValueExact());
        } catch (ArithmeticException tooLarge) {
            return false;
        }
    }

    /** Digit groups of the fact labels that read as a year or a day of month. */
    private static Set<Integer> labelYearsAndDays(List<Fact> facts) {
        Set<Integer> found = new LinkedHashSet<>();
        for (Fact fact : facts) {
            String label = fact.label();
            if (label == null) {
                continue;
            }
            Matcher matcher = LABEL_DIGITS.matcher(label);
            while (matcher.find()) {
                try {
                    int token = Integer.parseInt(matcher.group());
                    if ((token >= 1000 && token <= 9999) || (token >= 1 && token <= 31)) {
                        found.add(token);
                    }
                } catch (NumberFormatException tooLong) {
                    // a digit group beyond an int is neither a year nor a day
                }
            }
        }
        return found;
    }

    /**
     * A digit right after a letter, digit, dot or comma is part of a word,
     * and a figure whose dot is followed by more digits belongs to a longer
     * dotted sequence such as a version number — none of them are figures a
     * reader would quote.
     */
    private static boolean gluedToAWord(String text, int start, int end) {
        if (start > 0) {
            char before = text.charAt(start - 1);
            if (Character.isLetterOrDigit(before) || before == '.' || before == ',') {
                return true;
            }
        }
        return end + 1 < text.length() && text.charAt(end) == '.'
                && Character.isDigit(text.charAt(end + 1));
    }

    /** The figure as a number; its thousands separators removed. */
    private static BigDecimal parse(String raw) {
        try {
            return new BigDecimal(raw.replace(",", ""));
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
}
