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
 * and omitted when empty. The card also carries a summary area under the
 * widget that the screen fills as the dashboard summaries arrive:
 * showSummaryPending marks it 'Writing summaries…' while the call runs,
 * showSummary writes the checked summary text (with a 'Facts' button that
 * toggles the fact list, or the list alone when the text was dropped) and
 * showSummaryFailure leaves a small muted note. All text reaches the DOM
 * through textContent / attribute values; nothing is ever innerHTML'd.
 */

import type {
  DashboardWidget,
  WidgetFact,
  WidgetSummary,
} from "../api/types.js";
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
 * ui-bar-chart (x-field, y-field, format, aria-label), line-chart ->
 * ui-line-chart (x-field, comma-joined y-fields, format, aria-label) and
 * table -> ui-table with one {field, label} column per spec field. Charts
 * carry no title attribute — the card already shows the widget title and the
 * chart would repeat it — but they get aria-label so the widget stays
 * accessible.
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
  chart.setAttribute("aria-label", widget.title);
  chart.setAttribute("x-field", widget.x ?? "");
  chart.setAttribute("y-field", widget.y[0] ?? "");
  applyFormat(chart, widget);
  return chart;
}

function lineChartElement(widget: DashboardWidget): HTMLElement {
  const chart = document.createElement("ui-line-chart");
  chart.setAttribute("aria-label", widget.title);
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

/** Grouping thousands separators, no decimals for whole numbers. */
const FACT_NUMBER_FORMAT = new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 });

/** Grouping with two decimals kept for fractional values: 2104331.2 -> '2,104,331.20'. */
const FACT_DECIMAL_FORMAT = new Intl.NumberFormat("en-US", {
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

/** One fact value: fractional values keep two decimals, whole numbers none. */
function factValue(value: number): string {
  return Number.isInteger(value)
    ? FACT_NUMBER_FORMAT.format(value)
    : FACT_DECIMAL_FORMAT.format(value);
}

/**
 * The reader-facing name of a fact: WidgetFacts names facts after their
 * measure, so an exact known name or a known trailing segment labels it;
 * anything else keeps its underscores-for-spaces text.
 */
const FACT_LABELS: Record<string, string> = {
  value: "Value",
  row_count: "Rows",
  total: "Total",
  highest: "Highest",
  lowest: "Lowest",
  points: "Points",
  first: "First",
  last: "Last",
  top_share_pct: "Top share",
  change_pct: "Change",
  biggest_increase: "Biggest increase",
  biggest_decrease: "Biggest decrease",
};

function factLabel(name: string): string {
  const exact = FACT_LABELS[name];
  if (exact !== undefined) {
    return exact;
  }
  for (const suffix of Object.keys(FACT_LABELS)) {
    if (name.endsWith(`_${suffix}`)) {
      return FACT_LABELS[suffix];
    }
  }
  return name.replace(/_/g, " ");
}

/** One fact line: "Highest: Mar 2026 — 2,104,331.20", label omitted when none. */
function factLine(fact: WidgetFact): string {
  const value = factValue(fact.value);
  return fact.label === null
    ? `${factLabel(fact.name)}: ${value}`
    : `${factLabel(fact.name)}: ${fact.label} — ${value}`;
}

/** The checked facts as a short plain-text list. */
function factList(facts: WidgetFact[]): HTMLElement {
  const list = document.createElement("ul");
  list.className = "widget-facts";
  list.setAttribute("data-facts", "");
  for (const fact of facts) {
    const item = document.createElement("li");
    item.textContent = factLine(fact);
    list.appendChild(item);
  }
  return list;
}

/** A 'Facts' ui-button that shows/hides the given list. */
function factsButton(list: HTMLElement): HTMLElement {
  const button = document.createElement("ui-button");
  button.setAttribute("label", "Facts");
  button.setAttribute("variant", "ghost");
  button.setAttribute("data-action", "show-facts");
  button.addEventListener("click", () => {
    list.hidden = !list.hidden;
  });
  return button;
}

/** A muted one-line note (pending text, failure note) in the summary area. */
function summaryNote(className: string, content: string): HTMLElement {
  const text = document.createElement("ui-text");
  text.className = className;
  text.setAttribute("color", "var(--console-text-muted)");
  text.setAttribute("content", content);
  return text;
}

/** The card's summary area; null for cards not built by createWidgetCard. */
function summaryArea(card: HTMLElement): HTMLElement | null {
  return card.querySelector<HTMLElement>("[data-summary]");
}

/** Marks the summary area 'Writing summaries…' while the summary call runs. */
export function showSummaryPending(card: HTMLElement): void {
  const area = summaryArea(card);
  if (area === null) {
    return;
  }
  area.replaceChildren(summaryNote("widget-summary-pending", "Writing summaries…"));
  area.hidden = false;
}

/** Leaves a small muted note where the summary would be; the widget stays. */
export function showSummaryFailure(card: HTMLElement, message: string): void {
  const area = summaryArea(card);
  if (area === null) {
    return;
  }
  area.replaceChildren(summaryNote("widget-summary-failure", message));
  area.hidden = false;
}

/** Hides and empties the summary area (summaries off, or nothing to show). */
export function clearSummary(card: HTMLElement): void {
  const area = summaryArea(card);
  if (area === null) {
    return;
  }
  area.replaceChildren();
  area.hidden = true;
}

/**
 * Shows one widget's summary under its widget: the text as a paragraph and a
 * hidden fact list behind a 'Facts' button; when the text was dropped (null)
 * but facts exist, the list shows directly without the button. A summary with
 * neither text nor facts leaves the area empty and hidden.
 */
export function showSummary(card: HTMLElement, summary: WidgetSummary): void {
  const area = summaryArea(card);
  if (area === null) {
    return;
  }
  const text = summary.text !== null && summary.text.trim() !== "" ? summary.text : null;
  if (text === null && summary.facts.length === 0) {
    area.replaceChildren();
    area.hidden = true;
    return;
  }
  const children: HTMLElement[] = [];
  if (text !== null) {
    const paragraph = document.createElement("ui-text");
    paragraph.className = "widget-summary-text";
    paragraph.setAttribute("content", text);
    children.push(paragraph);
  }
  if (summary.facts.length > 0) {
    const list = factList(summary.facts);
    if (text !== null) {
      list.hidden = true;
      children.push(factsButton(list));
    }
    children.push(list);
  }
  area.replaceChildren(...children);
  area.hidden = false;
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

  const summary = document.createElement("div");
  summary.className = "widget-summary";
  summary.setAttribute("data-summary", widget.id);
  summary.hidden = true;
  card.appendChild(summary);

  card.appendChild(queryButton);
  card.appendChild(queryLine);
  return card;
}
