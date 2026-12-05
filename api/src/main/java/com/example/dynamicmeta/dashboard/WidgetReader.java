package com.example.dynamicmeta.dashboard;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.example.dynamicmeta.data.DataQueryService;

/**
 * Runs one validated widget's own query and returns its rows exactly as the
 * read-only data API would. {@link #through} delegates to the very
 * {@link DataQueryService} behind the HTTP endpoints, with the parameter map
 * {@link WidgetQueryParameters} produces, so a summary is computed from the
 * same numbers a browser fetches. Keeping it an interface lets tests supply
 * canned rows without a database.
 */
public interface WidgetReader {

    /** The rows the widget's query returned, keyed by its output names. */
    List<Map<String, Object>> rows(DashboardWidget widget) throws SQLException;

    /** A reader that runs widget queries through the read-only data service. */
    static WidgetReader through(DataQueryService dataQueryService) {
        Objects.requireNonNull(dataQueryService, "dataQueryService");
        return widget -> read(dataQueryService, widget);
    }

    /**
     * The widget's {@code source:entity} split and run: table widgets page
     * rows (the count is not needed), kpis and charts run the aggregate
     * query. The entity format and the parameters were validated before the
     * widget reaches a reader, but the schema or graph may have changed since:
     * what fails here — a missing source or entity, a refused related group,
     * or the database — surfaces as a runtime failure or SQLException, which
     * the summarizer turns into one generic {@link WidgetQueryException}.
     */
    private static List<Map<String, Object>> read(DataQueryService service,
                                                  DashboardWidget widget) throws SQLException {
        int colon = widget.entity().indexOf(':');
        String source = widget.entity().substring(0, colon);
        String entity = widget.entity().substring(colon + 1);
        Map<String, List<String>> parameters = WidgetQueryParameters.toParameters(widget);
        if (DashboardWidget.TYPE_TABLE.equals(widget.type())) {
            return service.query(source, entity, parameters, false).items();
        }
        return service.aggregate(source, entity, parameters).rows();
    }
}
