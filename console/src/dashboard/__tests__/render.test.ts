import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import type {
  ColumnCategory,
  DashboardWidget,
  SchemaGraph,
} from "../../api/types.js";
import { loadValueFormatter } from "../facts.js";
import { createWidget, createWidgetCard, showSummary } from "../render.js";

installDom();

// Components extend HTMLElement at import time: registered only after
// installDom(), exactly as in the other DOM tests.
const { ComponentRegistry } = await import("@visual-ui/core");
const { registerNativeComponents } = await import("@visual-ui/components");
registerNativeComponents(new ComponentRegistry());

// CV-004: fact lines format through the library's formatValue; load it
// exactly as the screen does before it draws summaries.
await loadValueFormatter();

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

/** A one-entity graph giving every named column its category. */
function graphWith(
  entityId: string,
  columns: readonly (readonly [string, ColumnCategory])[],
): SchemaGraph {
  const [source, name] = entityId.split(":");
  return {
    specVersion: "1",
    generatedAt: "2026-12-01T00:00:00Z",
    sources: [],
    entities: [
      {
        id: entityId,
        source,
        name,
        kind: "table",
        label: null,
        description: null,
        keyColumns: [],
        columns: columns.map(([column, category]) => ({
          id: `${entityId}.${column}`,
          name: column,
          type: category.toLowerCase(),
          category,
          nullable: true,
          label: null,
          description: null,
        })),
        baseTables: [],
      },
    ],
    relationships: [],
    orphans: [],
  };
}

/** The invoices entity: money, dates, status text and a paid flag. */
const INVOICES_GRAPH = graphWith("billing:invoices", [
  ["id", "NUMBER"],
  ["status", "TEXT"],
  ["paid", "BOOLEAN"],
  ["created_at", "TIMESTAMP"],
  ["due_date", "DATE"],
  ["amount", "NUMBER"],
  ["tax_total", "NUMBER"],
]);

/** The parsed columns attribute of a table widget element. */
function parsedColumns(element: HTMLElement): Record<string, unknown>[] {
  const raw: unknown = JSON.parse(element.getAttribute("columns") ?? "[]");
  assert.ok(Array.isArray(raw), "columns is a JSON array");
  return raw as Record<string, unknown>[];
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
  // CV-003: points become clickable (point-click is listened to later).
  assert.equal(attributes(element)["interactive"], "");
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
  assert.equal(attributes(element)["interactive"], "");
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

test("a table widget without a graph stays on plain {field, label} columns", () => {
  const element = createWidget(
    makeWidget({
      type: "table",
      title: "Recent invoices",
      entity: "billing:invoices",
      fields: ["id", "status", "amount"],
    }),
  );

  assert.equal(element.tagName, "UI-TABLE");
  assert.deepEqual(parsedColumns(element), [
    { field: "id", label: "id" },
    { field: "status", label: "status" },
    { field: "amount", label: "amount" },
  ]);
});

test("table columns are typed from the graph categories", () => {
  const element = createWidget(
    makeWidget({
      type: "table",
      entity: "billing:invoices",
      fields: ["id", "status", "paid", "created_at", "due_date", "amount"],
    }),
    INVOICES_GRAPH,
  );

  assert.deepEqual(
    parsedColumns(element).map((column) => [column.field, column.type]),
    [
      ["id", "number"], // NUMBER columns count, whatever the name
      ["status", undefined], // TEXT has no type attribute
      ["paid", "text"], // BOOLEAN is declared as an explicit text cell
      ["created_at", "date"],
      ["due_date", "date"],
      ["amount", "number"],
    ],
  );
});

test("a currency widget types money-named NUMBER columns as currency", () => {
  const element = createWidget(
    makeWidget({
      type: "table",
      entity: "billing:invoices",
      fields: ["id", "amount", "tax_total", "created_at"],
      format: "currency",
    }),
    INVOICES_GRAPH,
  );

  assert.deepEqual(
    parsedColumns(element).map((column) => [column.field, column.type]),
    [
      ["id", "number"], // NUMBER but no money word in the name
      ["amount", "currency"],
      ["tax_total", "currency"],
      ["created_at", "date"],
    ],
  );
});

test("columns the graph does not know stay untyped", () => {
  const element = createWidget(
    makeWidget({ type: "table", entity: "billing:invoices", fields: ["ghost"] }),
    graphWith("billing:orders", [["ghost", "NUMBER"]]),
  );
  assert.deepEqual(
    parsedColumns(element),
    [{ field: "ghost", label: "ghost" }],
    "a different entity must not type the column",
  );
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
  assert.equal(button.parentElement?.className, "widget-footer", "the button sits in the footer row");
  assert.equal(card.getAttribute("data-widget-type"), "bar-chart");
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

test("Show query and Facts share one footer row", () => {
  const card = createWidgetCard(makeWidget({ title: "Total revenue", y: ["sum_amount"] }));
  showSummary(card, {
    text: "Revenue reached 8.4m.",
    facts: [{ name: "value", label: null, value: 8400000 }],
  });

  const footer = card.querySelector<HTMLElement>(".widget-footer");
  assert.ok(footer, "the card has a footer row");
  assert.deepEqual(
    [...footer.querySelectorAll("ui-button")].map((button) =>
      button.getAttribute("data-action"),
    ),
    ["show-query", "show-facts"],
    "both ghost buttons are side by side in the footer",
  );
  for (const action of ["show-query", "show-facts"]) {
    assert.equal(
      footer.querySelector(`ui-button[data-action='${action}']`)?.getAttribute("variant"),
      "ghost",
      `the ${action} button is a ghost button`,
    );
  }
  assert.equal(
    card.querySelector("[data-summary] ui-button[data-action='show-facts']"),
    null,
    "the Facts button left the summary area for the footer",
  );

  const list = card.querySelector<HTMLElement>(".widget-facts");
  assert.ok(list);
  assert.equal(list.hidden, true, "the facts list still hides behind the button");
  footer.querySelector<HTMLElement>("ui-button[data-action='show-facts']")?.click();
  assert.equal(list.hidden, false, "and the footer button toggles it");
});

test("the facts list formats each number by the widget's format", () => {
  const card = createWidgetCard(
    makeWidget({
      type: "bar-chart",
      title: "Revenue by month",
      y: ["sum_amount"],
      format: "currency",
    }),
  );
  showSummary(
    card,
    {
      text: "Revenue peaked in November.",
      facts: [
        { name: "sum_amount_highest", label: "Nov 2026", value: 2708725.63 },
        { name: "sum_amount_total", label: null, value: 40666508.72 },
        { name: "sum_amount_top_share_pct", label: null, value: 46.2 },
        { name: "sum_amount_points", label: null, value: 24 },
      ],
    },
    "currency",
  );
  const list = card.querySelector<HTMLElement>(".widget-facts");
  assert.ok(list, "the facts ride under the summary text");
  assert.deepEqual(
    [...list.querySelectorAll("li")].map((item) => item.textContent),
    [
      "Highest: Nov 2026 — $2,708,725.63",
      "Total: $40,666,508.72",
      "Top share: 46.2%",
      "Points: 24",
    ],
    "money carries $, percentages carry %, counts stay plain",
  );
});

test("a re-rendered summary replaces rather than stacks footer buttons", () => {
  const card = createWidgetCard(makeWidget({ title: "Total revenue", y: ["sum_amount"] }));
  const summary = {
    text: "Revenue reached 8.4m.",
    facts: [{ name: "value", label: null, value: 8400000 }],
  };
  showSummary(card, summary);
  showSummary(card, summary);

  const footer = card.querySelector<HTMLElement>(".widget-footer");
  assert.ok(footer);
  assert.equal(
    footer.querySelectorAll("ui-button[data-action='show-facts']").length,
    1,
    "one Facts button per card, even after a second pass",
  );
});

test("a facts-only summary needs no button and clears the old one", () => {
  const card = createWidgetCard(makeWidget({ title: "Total revenue", y: ["sum_amount"] }));
  showSummary(card, {
    text: "Revenue reached 8.4m.",
    facts: [{ name: "value", label: null, value: 8400000 }],
  });
  showSummary(card, {
    text: null,
    facts: [{ name: "value", label: null, value: 8400000 }],
  });

  const footer = card.querySelector<HTMLElement>(".widget-footer");
  assert.ok(footer);
  assert.equal(
    footer.querySelector("ui-button[data-action='show-facts']"),
    null,
    "a visible list needs no toggle button",
  );
});
