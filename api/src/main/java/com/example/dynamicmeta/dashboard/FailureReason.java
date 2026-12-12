package com.example.dynamicmeta.dashboard;

import java.util.List;

/** Turns validator details into a short, user-facing explanation. */
public final class FailureReason {

    private static final String FALLBACK =
            "I could not turn that question into a valid dashboard.";

    private FailureReason() {
    }

    /** Returns the first recognised plain-language reason, or the fallback. */
    public static String from(List<String> errors) {
        if (errors != null) {
            for (String error : errors) {
                if (error == null) {
                    continue;
                }
                error = error.toLowerCase(java.util.Locale.ROOT);
                if (error.contains("unknown column") || error.contains("has no column")) {
                    return "The question needs a column this data does not have.";
                }
                if (error.contains("unknown entity")) {
                    return "The question needs a table this data does not have.";
                }
                if (error.contains("avg cannot be combined across databases; use sum and count")) {
                    return "Averages cannot be combined across two databases yet; try a total or a count.";
                }
                if (error.contains("date buckets are not supported across cross-source link chains")) {
                    return "Grouping by date across two databases is not supported yet.";
                }
                if (error.contains("a link chain may have at most 3 links")) {
                    return "That needs more than 3 linked tables.";
                }
            }
        }
        return FALLBACK;
    }
}
