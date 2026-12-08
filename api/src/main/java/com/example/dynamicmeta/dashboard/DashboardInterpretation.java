package com.example.dynamicmeta.dashboard;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * What the model understood before it builds any widget: the question
 * {@link #restated()} in one plain sentence, the {@link #measure()} as
 * function and column, the entity the answer starts {@link #from()}, the
 * {@link #filters()} and the {@link #breakdown()} in plain words, and the
 * {@link #assumptions()} made. The LLM writes it with the spec and the prompt
 * requires the widgets to match it, so a wrong reading shows up in the
 * interpretation instead of hiding inside the widgets. It is optional: a spec
 * from an older answer carries none and stays valid. The list fields are
 * optional in the JSON and become empty collections here. Every field is
 * plain display text, bounded by the validator, and never reaches SQL.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DashboardInterpretation(
        String restated,
        String measure,
        String from,
        List<String> filters,
        String breakdown,
        List<String> assumptions) {

    public DashboardInterpretation {
        filters = filters == null ? List.of() : List.copyOf(filters);
        assumptions = assumptions == null ? List.of() : List.copyOf(assumptions);
    }
}
