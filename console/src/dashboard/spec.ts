/**
 * DB-007: turns one dashboard widget into the read-only data API URL it
 * needs, so the console renders widgets by running each widget's own query
 * through the normal endpoints — no numbers ever come from the spec.
 * <p>
 * Aggregate widgets (kpi, bar-chart, line-chart) become
 * {@code GET /api/data/{source}/{entity}/aggregate} with the same parameter
 * names WidgetQueryParameters.java builds server-side: comma-joined
 * {@code group} and {@code metric}, every filter under its
 * {@code prefix.column} key, then {@code sort} and {@code limit}. Tables
 * become {@code GET /api/data/{source}/{entity}} with comma-joined
 * {@code fields} instead, and a default limit of 25 when the spec names
 * none. Path segments are URL-encoded; parameters are built with
 * URLSearchParams, so no widget text ever needs escaping by hand.
 */

import type {
  AggregateResult,
  DataPage,
  DashboardWidget,
} from "../api/types.js";

/** The response a widget query returns: aggregate rows or one data page. */
export type WidgetQueryResponse = AggregateResult | DataPage;

/** Default row count for table widgets whose spec names no limit. */
const TABLE_DEFAULT_LIMIT = 25;

/** Appends a query string when the params are non-empty, so bare GETs stay bare. */
function withQuery(path: string, params: URLSearchParams): string {
  const query = params.toString();
  return query ? `${path}?${query}` : path;
}

/** Splits "source:entity" at the first colon, like the server resolves it. */
function splitEntity(entity: string): { source: string; entity: string } {
  const colon = entity.indexOf(":");
  if (colon <= 0) {
    throw new Error(`widget entity must be 'source:entity', found '${entity}'`);
  }
  return { source: entity.slice(0, colon), entity: entity.slice(colon + 1) };
}

/** The encoded /api/data/{source}/{entity} base path of a widget's entity. */
function dataPath(widget: DashboardWidget): string {
  const parts = splitEntity(widget.entity);
  return `/api/data/${encodeURIComponent(parts.source)}/${
    encodeURIComponent(parts.entity)
  }`;
}

/** True for the three aggregate widget kinds, false for tables. */
export function isAggregateWidget(widget: DashboardWidget): boolean {
  return widget.type !== "table";
}

/**
 * The URL of the query that fills one widget: the aggregate endpoint for
 * kpi, bar-chart and line-chart, the plain row endpoint for tables.
 */
export function widgetUrl(widget: DashboardWidget): string {
  const path = isAggregateWidget(widget)
    ? `${dataPath(widget)}/aggregate`
    : dataPath(widget);
  const params = new URLSearchParams();
  if (isAggregateWidget(widget)) {
    if (widget.groupBy.length > 0) {
      params.set("group", widget.groupBy.join(","));
    }
    if (widget.metrics.length > 0) {
      params.set("metric", widget.metrics.join(","));
    }
  } else if (widget.fields.length > 0) {
    params.set("fields", widget.fields.join(","));
  }
  for (const [name, value] of Object.entries(widget.filters)) {
    params.set(name, value);
  }
  if (widget.sort !== null && widget.sort !== "") {
    params.set("sort", widget.sort);
  }
  if (widget.limit !== null) {
    params.set("limit", String(widget.limit));
  } else if (!isAggregateWidget(widget)) {
    params.set("limit", String(TABLE_DEFAULT_LIMIT));
  }
  return withQuery(path, params);
}

/** Narrows to a data page: only DataPage carries items. */
function isDataPage(response: WidgetQueryResponse): response is DataPage {
  return "items" in response;
}

/**
 * The total row count a table widget's data page reports (DataPage.total), or
 * null for aggregate widgets and for a page whose total is absent (the caller
 * sent total=false). The screen writes it as data-bound-total so ui-table can
 * show "Showing 1–25 of 8,860"; components older than 0.4.1 ignore it.
 */
export function widgetTotal(
  widget: DashboardWidget,
  response: WidgetQueryResponse,
): number | null {
  if (isAggregateWidget(widget) || !isDataPage(response)) {
    return null;
  }
  return typeof response.total === "number" ? response.total : null;
}

/**
 * The row array a widget's response holds: AggregateResult.rows for the
 * aggregate widget kinds, DataPage.items for tables.
 */
export function widgetRows(
  widget: DashboardWidget,
  response: WidgetQueryResponse,
): Record<string, unknown>[] {
  if (isAggregateWidget(widget)) {
    if (isDataPage(response)) {
      throw new Error(`widget '${widget.id}' needs an aggregate response`);
    }
    return response.rows;
  }
  if (!isDataPage(response)) {
    throw new Error(`widget '${widget.id}' needs a data page response`);
  }
  return response.items;
}
