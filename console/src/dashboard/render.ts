/**
 * DB-008: turns one dashboard spec widget into its DOM.
 *
 * createWidget builds the widget component itself (ui-kpi, ui-bar-chart,
 * ui-line-chart or ui-table) with exactly the attributes the vendored 0.3.0
 * components document: aggregate widgets bind rows through value-field /
 * x-field / y-field(s) and tables declare their columns from the spec's
 * fields. The component never fetches — data-bound-rows and data-ds-status
 * are written later by the screen (dashboard/screen.ts) after it has run the
 * widget's own query, so no number ever comes from the spec.
 *
 * createWidgetCard wraps one widget in a ui-card with a 'Show query'
 * ui-button that toggles a small text line carrying widgetUrl(widget), so a
 * user can see the read-only query behind each tile. When the spec gives the
 * widget a description it is shown under the card title as a muted ui-text,
 * and omitted when empty. All text reaches the DOM through textContent /
 * attribute values; nothing is ever innerHTML'd.
 */

import type { DashboardWidget } from "../api/types.js";
import { widgetUrl } from "./spec.js";

/** Applies the spec's format when the widget names one. */
function applyFormat(element: HTMLElement, widget: DashboardWidget): void {
  if (widget.format !== null) {
    element.setAttribute("format", widget.format);
  }
}

/** Marks a widget element with its spec id, so the screen can find it back. */
function tagWidget(element: HTMLElement, widget: DashboardWidget): void {
  element.setAttribute("data-widget", widget.id);
  element.setAttribute("data-ds-status", "loading");
}

/**
 * The widget element for one spec widget: the tag and attributes follow the
 * widget type — kpi -> ui-kpi (label, value-field, format), bar-chart ->
 * ui-bar-chart (title, x-field, y-field, format), line-chart -> ui-line-chart
 * (title, x-field, comma-joined y-fields, format) and table -> ui-table with
 * one {field, label} column per spec field.
 */
export function createWidget(widget: DashboardWidget): HTMLElement {
  const element =
    widget.type === "kpi"
      ? kpiElement(widget)
      : widget.type === "bar-chart"
        ? barChartElement(widget)
        : widget.type === "line-chart"
          ? lineChartElement(widget)
          : tableElement(widget);
  tagWidget(element, widget);
  return element;
}

function kpiElement(widget: DashboardWidget): HTMLElement {
  const kpi = document.createElement("ui-kpi");
  kpi.setAttribute("label", widget.title);
  kpi.setAttribute("value-field", widget.y[0] ?? "");
  applyFormat(kpi, widget);
  return kpi;
}

function barChartElement(widget: DashboardWidget): HTMLElement {
  const chart = document.createElement("ui-bar-chart");
  chart.setAttribute("title", widget.title);
  chart.setAttribute("x-field", widget.x ?? "");
  chart.setAttribute("y-field", widget.y[0] ?? "");
  applyFormat(chart, widget);
  return chart;
}

function lineChartElement(widget: DashboardWidget): HTMLElement {
  const chart = document.createElement("ui-line-chart");
  chart.setAttribute("title", widget.title);
  chart.setAttribute("x-field", widget.x ?? "");
  chart.setAttribute("y-fields", widget.y.join(","));
  applyFormat(chart, widget);
  return chart;
}

function tableElement(widget: DashboardWidget): HTMLElement {
  const table = document.createElement("ui-table");
  table.setAttribute("columns", JSON.stringify(widget.fields.map(tableColumn)));
  return table;
}

/** One declared table column: the spec only names fields, so label = field. */
function tableColumn(field: string): { field: string; label: string } {
  return { field, label: field };
}

/**
 * The widget's plain-language description as a muted ui-text, or null when
 * the spec carries none: placed first inside the card, it shows under the
 * card title. ui-text renders the content with textContent, never HTML.
 */
function descriptionText(widget: DashboardWidget): HTMLElement | null {
  if (widget.description === null || widget.description.trim() === "") {
    return null;
  }
  const text = document.createElement("ui-text");
  text.className = "widget-description";
  text.setAttribute("color", "var(--console-text-muted)");
  text.setAttribute("content", widget.description);
  return text;
}

/**
 * The ui-card of one widget: the widget element, a 'Show query' button and
 * the hidden query line it toggles. Returns the card so the screen can place
 * it in the grid and load the widget's data through it.
 */
export function createWidgetCard(widget: DashboardWidget): HTMLElement {
  const card = document.createElement("ui-card");
  card.setAttribute("title", widget.title);
  card.setAttribute("data-widget-card", widget.id);

  const queryButton = document.createElement("ui-button");
  queryButton.setAttribute("label", "Show query");
  queryButton.setAttribute("variant", "ghost");
  queryButton.setAttribute("data-action", "show-query");

  const queryLine = document.createElement("div");
  queryLine.className = "widget-query";
  queryLine.hidden = true;
  queryLine.textContent = widgetUrl(widget);
  queryButton.addEventListener("click", () => {
    queryLine.hidden = !queryLine.hidden;
  });

  const description = descriptionText(widget);
  if (description !== null) {
    card.appendChild(description);
  }
  card.appendChild(createWidget(widget));
  card.appendChild(queryButton);
  card.appendChild(queryLine);
  return card;
}
