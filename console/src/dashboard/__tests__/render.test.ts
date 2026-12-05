import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import type { DashboardWidget } from "../../api/types.js";
import { createWidget, createWidgetCard } from "../render.js";

installDom();

// Components extend HTMLElement at import time: registered only after
// installDom(), exactly as in the other DOM tests.
const { ComponentRegistry } = await import("@visual-ui/core");
const { registerNativeComponents } = await import("@visual-ui/components");
registerNativeComponents(new ComponentRegistry());

/** Every field a delivered spec widget carries, overridable per test. */
type WidgetPatch = {
  [K in keyof DashboardWidget]?: DashboardWidget[K];
};

/** A kpi widget counting demo users, the base every test patches from. */
function makeWidget(patch: WidgetPatch): DashboardWidget {
  const base: DashboardWidget = {
    id: "w1",
    type: "kpi",
    title: "Widget",
    description: null,
    entity: "demo:users",
    groupBy: [],
    metrics: [],
    filters: {},
    fields: [],
    sort: null,
    limit: null,
    x: null,
    y: [],
    format: null,
  };
  return { ...base, ...patch };
}

/** The attributes of one built widget element as a plain record. */
function attributes(element: HTMLElement): Record<string, string> {
  const record: Record<string, string> = {};
  for (const attribute of element.attributes) {
    record[attribute.name] = attribute.value;
  }
  return record;
}

test("a kpi widget becomes ui-kpi with label, value-field and format", () => {
  const element = createWidget(
    makeWidget({
      title: "Total revenue",
      metrics: ["sum:amount"],
      y: ["sum_amount"],
      format: "currency",
    }),
  );

  assert.equal(element.tagName, "UI-KPI");
  assert.equal(attributes(element)["label"], "Total revenue");
  assert.equal(attributes(element)["value-field"], "sum_amount");
  assert.equal(attributes(element)["format"], "currency");
  assert.equal(attributes(element)["data-widget"], "w1");
  assert.equal(attributes(element)["data-ds-status"], "loading");
});

test("a kpi widget without a format carries no format attribute", () => {
  const element = createWidget(makeWidget({ y: ["count"] }));

  assert.equal(element.tagName, "UI-KPI");
  assert.equal(attributes(element)["format"], undefined);
});

test("a bar-chart widget becomes ui-bar-chart with x-field, y-field and format", () => {
  const element = createWidget(
    makeWidget({
      type: "bar-chart",
      title: "Revenue by month",
      metrics: ["sum:amount"],
      x: "created_at_month",
      y: ["sum_amount"],
      format: "currency",
    }),
  );

  assert.equal(element.tagName, "UI-BAR-CHART");
  // The card shows the title, so the chart must not repeat it; aria-label
  // carries it instead.
  assert.equal(attributes(element)["title"], undefined);
  assert.equal(attributes(element)["aria-label"], "Revenue by month");
  assert.equal(attributes(element)["x-field"], "created_at_month");
  assert.equal(attributes(element)["y-field"], "sum_amount");
  assert.equal(attributes(element)["format"], "currency");
});

test("a line-chart widget becomes ui-line-chart with comma-joined y-fields", () => {
  const element = createWidget(
    makeWidget({
      type: "line-chart",
      title: "Revenue and count",
      metrics: ["sum:amount", "count"],
      x: "created_at_month",
      y: ["sum_amount", "count"],
      format: "number",
    }),
  );

  assert.equal(element.tagName, "UI-LINE-CHART");
  assert.equal(attributes(element)["title"], undefined);
  assert.equal(attributes(element)["aria-label"], "Revenue and count");
  assert.equal(attributes(element)["x-field"], "created_at_month");
  assert.equal(attributes(element)["y-fields"], "sum_amount,count");
  assert.equal(attributes(element)["format"], "number");
});

test("a chart card shows the widget title once, on the card", () => {
  for (const type of ["bar-chart", "line-chart"] as const) {
    const card = createWidgetCard(
      makeWidget({
        type,
        title: "Revenue by month",
        metrics: ["count"],
        x: "created_at_month",
        y: ["count"],
      }),
    );

    assert.equal(card.getAttribute("title"), "Revenue by month");
    const chart = card.querySelector<HTMLElement>(
      type === "bar-chart" ? "ui-bar-chart" : "ui-line-chart",
    );
    assert.ok(chart, "the chart element sits inside the card");
    assert.equal(chart.getAttribute("title"), null, "the chart does not repeat the title");
    assert.equal(chart.getAttribute("aria-label"), "Revenue by month");
    // With no title attribute the component draws no visible heading, so the
    // title appears exactly once on the card.
    assert.equal(
      chart.shadowRoot?.querySelector('[part="title"]')?.textContent,
      "",
      "the chart renders no title of its own",
    );
  }
});

test("a table widget becomes ui-table with one column per spec field", () => {
  const element = createWidget(
    makeWidget({
      type: "table",
      title: "Recent invoices",
      fields: ["id", "status", "amount"],
    }),
  );

  assert.equal(element.tagName, "UI-TABLE");
  const columns: unknown = JSON.parse(element.getAttribute("columns") ?? "null");
  assert.deepEqual(columns, [
    { field: "id", label: "id" },
    { field: "status", label: "status" },
    { field: "amount", label: "amount" },
  ]);
});

test("the widget card wraps the widget with a Show query toggle", () => {
  const widget = makeWidget({
    type: "bar-chart",
    title: "Revenue by month",
    metrics: ["count"],
    x: "created_at_month",
    y: ["count"],
  });
  const card = createWidgetCard(widget);

  assert.equal(card.tagName, "UI-CARD");
  assert.equal(card.getAttribute("title"), "Revenue by month");
  const widgetElement = card.querySelector("ui-bar-chart");
  assert.ok(widgetElement, "the widget element sits inside the card");

  const button = card.querySelector<HTMLElement>("ui-button[data-action='show-query']");
  assert.ok(button, "the Show query button is on the card");
  const line = card.querySelector<HTMLElement>(".widget-query");
  assert.ok(line, "the query line is on the card");
  assert.equal(line.hidden, true, "the query line starts hidden");
  assert.match(line.textContent ?? "", /\/api\/data\/demo\/users\/aggregate/);

  button.click();
  assert.equal(line.hidden, false, "clicking the button shows the query");
  button.click();
  assert.equal(line.hidden, true, "clicking again hides the query");
});

test("the card shows the widget description as muted ui-text under the title", () => {
  const card = createWidgetCard(
    makeWidget({ description: "Paid invoices only; cancelled orders excluded." }),
  );

  const text = card.querySelector<HTMLElement>("ui-text.widget-description");
  assert.ok(text, "the description line is on the card");
  assert.equal(card.firstElementChild, text, "the description comes right after the card title");
  assert.equal(text.getAttribute("color"), "var(--console-text-muted)");
  // ui-text renders its content attribute with textContent, never as HTML.
  assert.equal(
    text.shadowRoot?.querySelector('[part="text"]')?.textContent,
    "Paid invoices only; cancelled orders excluded.",
  );
});

test("the card omits the description when the spec has none or a blank one", () => {
  for (const description of [null, "", "   "]) {
    const card = createWidgetCard(makeWidget({ description }));
    assert.equal(card.querySelector("ui-text.widget-description"), null);
    assert.equal(card.firstElementChild?.tagName, "UI-KPI");
  }
});
