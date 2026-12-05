import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import { ApiError, type ApiClient } from "../../api/client.js";
import type {
  AggregateResult,
  DashboardResult,
  DashboardSpec,
  DashboardWidget,
  DataPage,
} from "../../api/types.js";
import { widgetUrl } from "../spec.js";
import { startAsk } from "../screen.js";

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

const SPEC: DashboardSpec = {
  title: "Revenue overview",
  widgets: [
    makeWidget({
      id: "w1",
      title: "Invoice count",
      metrics: ["count"],
      y: ["count"],
    }),
    makeWidget({
      id: "w2",
      type: "bar-chart",
      title: "Revenue by month",
      entity: "billing:invoices",
      groupBy: ["created_at:month"],
      metrics: ["sum:amount"],
      x: "created_at_month",
      y: ["sum_amount"],
      format: "currency",
    }),
    makeWidget({
      id: "w3",
      type: "line-chart",
      title: "Count trend",
      entity: "billing:invoices",
      groupBy: ["created_at:month"],
      metrics: ["count"],
      x: "created_at_month",
      y: ["count"],
    }),
    makeWidget({
      id: "w4",
      type: "table",
      title: "Recent invoices",
      entity: "billing:invoices",
      fields: ["id", "status", "amount"],
    }),
  ],
};

/** An aggregate response for the demo/billing queries of the spec above. */
function aggregate(count: number, sum: number): AggregateResult {
  return {
    groups: ["created_at_month"],
    metrics: ["count", "sum_amount"],
    rows: [{ created_at_month: "2026-01", count, sum_amount: sum }],
  };
}

const PAGE: DataPage = {
  items: [{ id: 1, status: "paid", amount: 12.5 }],
  total: 1,
  limit: 25,
  offset: null,
};

/**
 * A fake ApiClient: generateDashboard records the questions and either
 * returns the spec (or {spec: null, errors}) or throws generateError; getJson
 * records the URLs and answers through responses (default: an aggregate
 * result for every URL). All other methods throw — this screen must not
 * touch them.
 */
function fakeClient(
  spec: DashboardSpec | null,
  options: {
    errors?: string[];
    generateError?: unknown;
    responses?: (url: string) => Promise<unknown>;
  } = {},
): { client: ApiClient; generated: string[]; urls: string[] } {
  const generated: string[] = [];
  const urls: string[] = [];
  const fail = async (): Promise<never> => {
    throw new Error("method not expected by this screen");
  };
  const client: ApiClient = {
    getGraph: fail,
    decideRelationship: fail,
    addManualRelationship: fail,
    removeRelationship: fail,
    setLabel: fail,
    removeLabel: fail,
    listEntities: fail,
    queryEntity: fail,
    getDrift: fail,
    acceptDrift: fail,
    confirmRename: fail,
    generateDashboard: async (question): Promise<DashboardResult> => {
      generated.push(question);
      if (options.generateError !== undefined) {
        throw options.generateError;
      }
      if (spec === null) {
        return { spec: null, errors: options.errors ?? [], attempts: 1 };
      }
      return { spec, errors: [], attempts: 1 };
    },
    queryAggregate: fail,
    getJson: async <T>(url: string): Promise<T> => {
      urls.push(url);
      if (options.responses === undefined) {
        throw new Error("no widget responses wired");
      }
      return (await options.responses(url)) as T;
    },
  };
  return { client, generated, urls };
}

/** Answers an aggregate result for aggregate URLs and a data page for tables. */
function defaultResponses(): (url: string) => Promise<unknown> {
  return async (url) => (url.includes("/aggregate") ? aggregate(7, 12.5) : PAGE);
}

/** ui-input keeps its current value on the element; tests read it there. */
interface ValueElement extends HTMLElement {
  value: string;
}

/** Mounts the screen in a fresh attached container. */
function mount(client: ApiClient): { container: HTMLElement; done: () => Promise<void> } {
  const container = document.createElement("div");
  document.body.appendChild(container);
  const done = startAsk(container, client);
  return { container, done };
}

/** The question input, the Generate button and the error banner of a screen. */
function questionInput(container: HTMLElement): ValueElement {
  const found = container.querySelector<ValueElement>(
    "ui-input[data-input='question']",
  );
  assert.ok(found, "the question input is on screen");
  return found;
}

function generateButton(container: HTMLElement): HTMLElement {
  const found = container.querySelector<HTMLElement>(
    "ui-button[data-action='generate']",
  );
  assert.ok(found, "the Generate button is on screen");
  return found;
}

function errorArea(container: HTMLElement): HTMLElement {
  const found = container.querySelector<HTMLElement>(".screen-error");
  assert.ok(found, "the screen banner is present");
  return found;
}

/** The ids of the widget elements on screen, in DOM order. */
function widgetIds(container: HTMLElement): string[] {
  return [...container.querySelectorAll("[data-widget]")].map((element) =>
    element.getAttribute("data-widget") ?? "",
  );
}

/** Types a question and presses Generate, waiting for the screen to settle. */
async function ask(
  container: HTMLElement,
  done: () => Promise<void>,
  question: string,
): Promise<void> {
  questionInput(container).value = question;
  generateButton(container).click();
  await done();
}

test("Generate renders the spec title, a kpi-first grid and loads every widget URL", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.deepEqual(fake.generated, ["revenue by month"]);
  assert.deepEqual(fake.urls, SPEC.widgets.map((widget) => widgetUrl(widget)));

  const title = container.querySelector<HTMLElement>(".dashboard-title");
  assert.ok(title, "the spec title is on screen");
  assert.equal(title.textContent, "Revenue overview");

  const grid = container.querySelector(".dashboard-grid");
  assert.ok(grid, "the widget grid is on screen");
  const kpiRow = grid.querySelector(".dashboard-row");
  assert.ok(kpiRow, "the kpis share one row first");
  assert.deepEqual(
    [...kpiRow.querySelectorAll("[data-widget]")].map((element) =>
      element.getAttribute("data-widget"),
    ),
    ["w1"],
    "only the kpi sits in the first row",
  );
  assert.deepEqual(widgetIds(container), ["w1", "w2", "w3", "w4"]);

  const kpi = container.querySelector<HTMLElement>("ui-kpi[data-widget='w1']");
  assert.ok(kpi);
  assert.deepEqual(JSON.parse(kpi.getAttribute("data-bound-rows") ?? "null"), [
    { created_at_month: "2026-01", count: 7, sum_amount: 12.5 },
  ]);
  assert.equal(kpi.getAttribute("data-ds-status"), "ready");

  const table = container.querySelector<HTMLElement>("ui-table[data-widget='w4']");
  assert.ok(table);
  assert.deepEqual(JSON.parse(table.getAttribute("data-bound-rows") ?? "null"), PAGE.items);
  assert.equal(table.getAttribute("data-ds-status"), "ready");
});

test("an empty aggregate answer sets data-ds-status=empty", async () => {
  const fake = fakeClient(SPEC, {
    responses: async (url) =>
      url.includes("/aggregate") ? { groups: [], metrics: [], rows: [] } : PAGE,
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const kpi = container.querySelector<HTMLElement>("ui-kpi[data-widget='w1']");
  assert.ok(kpi);
  assert.equal(kpi.getAttribute("data-ds-status"), "empty");
  assert.equal(kpi.getAttribute("data-bound-rows"), "[]");
});

test("a failed widget query sets data-ds-status=error on that widget only", async () => {
  const failingUrl = widgetUrl(SPEC.widgets[1]);
  const fake = fakeClient(SPEC, {
    responses: async (url) => {
      if (url === failingUrl) {
        throw new ApiError(502, "Database query failed");
      }
      return defaultResponses()(url);
    },
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const broken = container.querySelector<HTMLElement>("ui-bar-chart[data-widget='w2']");
  assert.ok(broken);
  assert.equal(broken.getAttribute("data-ds-status"), "error");
  assert.equal(broken.getAttribute("data-ds-error"), "Database query failed");

  const kpi = container.querySelector<HTMLElement>("ui-kpi[data-widget='w1']");
  assert.ok(kpi);
  assert.equal(kpi.getAttribute("data-ds-status"), "ready", "the other widgets still load");
  assert.equal(errorArea(container).hidden, true, "the failure stays on the widget");
});

test("a spec that failed validation shows its errors above an empty grid", async () => {
  const fake = fakeClient(null, {
    errors: ["widget w1: unknown column 'amount'", "widget w2: unknown entity"],
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "nonsense question");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  assert.equal(
    area.textContent,
    "widget w1: unknown column 'amount'; widget w2: unknown entity",
  );
  assert.deepEqual(widgetIds(container), [], "no widgets are rendered");
  assert.equal(
    container.querySelectorAll(".dashboard-grid > *").length,
    0,
    "the grid under the banner is empty",
  );
  assert.deepEqual(fake.urls, [], "no widget query runs after a failed generate");
});

test("an ApiError from generate shows its message above an empty grid", async () => {
  const fake = fakeClient(SPEC, {
    generateError: new ApiError(503, "the schema summary is unavailable"),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  assert.equal(area.textContent, "the schema summary is unavailable");
  assert.deepEqual(widgetIds(container), []);
});

test("the mic button is hidden when speech recognition is unavailable", () => {
  // happy-dom has no SpeechRecognition, so the button must hide, not vanish.
  const fake = fakeClient(SPEC);
  const { container } = mount(fake.client);

  const mic = container.querySelector<HTMLElement>("ui-button[data-action='mic']");
  assert.ok(mic, "the mic button is in the layout");
  assert.equal(mic.hidden, true);
});

test("while generating the button is disabled and Building dashboard… shows", async () => {
  let release: ((result: DashboardResult) => void) | undefined;
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  fake.client.generateDashboard = () =>
    new Promise<DashboardResult>((resolve) => {
      release = resolve;
    });
  const { container, done } = mount(fake.client);

  questionInput(container).value = "revenue by month";
  generateButton(container).click();

  const button = generateButton(container);
  assert.equal(button.hasAttribute("disabled"), true, "the button is disabled");
  const status = container.querySelector<HTMLElement>("ui-text[data-info='status']");
  assert.ok(status);
  assert.equal(status.getAttribute("content"), "Building dashboard…");

  release?.({ spec: SPEC, errors: [], attempts: 1 });
  await done();

  assert.equal(button.hasAttribute("disabled"), false, "the button is back");
  assert.equal(status.getAttribute("content"), "", "the status is cleared");
});

test("an empty question asks for input instead of calling the API", async () => {
  const fake = fakeClient(SPEC);
  const { container, done } = mount(fake.client);

  await ask(container, done, "");

  assert.deepEqual(fake.generated, [], "the API is not called");
  assert.equal(errorArea(container).textContent, "Type a question first.");
});

test("successful questions become quick picks, newest first, capped at five", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  for (const question of ["q1", "q2", "q3", "q4", "q5", "q6"]) {
    await ask(container, done, question);
  }

  const picks = [
    ...container.querySelectorAll<HTMLElement>("ui-button[data-action='quick-question']"),
  ];
  assert.equal(picks.length, 5, "only the last five are kept");
  assert.deepEqual(
    picks.map((pick) => pick.getAttribute("label")),
    ["q6", "q5", "q4", "q3", "q2"],
    "the newest question comes first",
  );

  // Clicking a quick pick refills the input and generates again.
  fake.generated.length = 0;
  picks[2].click();
  await done();
  assert.deepEqual(fake.generated, ["q4"]);
  assert.equal(questionInput(container).value, "q4");
});
