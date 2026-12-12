import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import { ApiError, type ApiClient } from "../../api/client.js";
import type {
  AggregateResult,
  DashboardInterpretation,
  DashboardResult,
  DashboardSpec,
  DashboardSummaries,
  DashboardWidget,
  DataPage,
  SchemaGraph,
} from "../../api/types.js";
import { widgetUrl } from "../spec.js";
import type { SpeechSynthesisLike } from "../read-aloud.js";
import { startAsk, type AskTimers } from "../screen.js";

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
 * The graph behind SPEC: billing:invoices has the typed columns CV-003's
 * table widgets read, demo:users the ones the aggregates would use.
 */
const GRAPH: SchemaGraph = {
  specVersion: "1",
  generatedAt: "2026-12-01T00:00:00Z",
  sources: [],
  entities: [
    {
      id: "billing:invoices",
      source: "billing",
      name: "invoices",
      kind: "table",
      label: null,
      description: null,
      keyColumns: ["id"],
      columns: [
        {
          id: "billing:invoices.id",
          name: "id",
          type: "bigint",
          category: "NUMBER",
          nullable: false,
          label: null,
          description: null,
        },
        {
          id: "billing:invoices.status",
          name: "status",
          type: "text",
          category: "TEXT",
          nullable: false,
          label: null,
          description: null,
        },
        {
          id: "billing:invoices.amount",
          name: "amount",
          type: "numeric",
          category: "NUMBER",
          nullable: false,
          label: null,
          description: null,
        },
        {
          id: "billing:invoices.created_at",
          name: "created_at",
          type: "timestamp",
          category: "TIMESTAMP",
          nullable: false,
          label: null,
          description: null,
        },
      ],
      baseTables: [],
    },
  ],
  relationships: [],
  orphans: [],
};

/**
 * A fake ApiClient: generateDashboard records the questions and the previous
 * spec of each call (null when none was sent) and either returns the spec (or
 * {spec: null, errors}) or throws generateError; getGraph records the calls
 * and answers with graph (default GRAPH; graphError makes every call throw).
 * getJson records the URLs and answers through responses (default: an
 * aggregate result for every URL). summarizeDashboard records the specs and
 * answers through summaries (default: null, i.e. summaries are off). All
 * other methods throw — this screen must not touch them.
 */
function fakeClient(
  spec: DashboardSpec | null,
  options: {
    errors?: string[];
    generateError?: unknown;
    responses?: (url: string) => Promise<unknown>;
    summaries?: DashboardSummaries | null;
    summaryError?: unknown;
    graph?: SchemaGraph;
    graphError?: unknown;
  } = {},
): {
  client: ApiClient;
  generated: string[];
  sentPrevious: (DashboardSpec | null)[];
  urls: string[];
  summarySpecs: DashboardSpec[];
  graphCalls: number;
} {
  const generated: string[] = [];
  const sentPrevious: (DashboardSpec | null)[] = [];
  const urls: string[] = [];
  const summarySpecs: DashboardSpec[] = [];
  const state = { graphCalls: 0 };
  const fail = async (): Promise<never> => {
    throw new Error("method not expected by this screen");
  };
  const client: ApiClient = {
    getGraph: async (): Promise<SchemaGraph> => {
      state.graphCalls += 1;
      if (options.graphError !== undefined) {
        throw options.graphError;
      }
      return options.graph ?? GRAPH;
    },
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
    generateDashboard: async (question, previous): Promise<DashboardResult> => {
      generated.push(question);
      sentPrevious.push(previous ?? null);
      if (options.generateError !== undefined) {
        throw options.generateError;
      }
      if (spec === null) {
        return { spec: null, errors: options.errors ?? [], attempts: 1 };
      }
      return { spec, errors: [], attempts: 1 };
    },
    summarizeDashboard: async (asked): Promise<DashboardSummaries | null> => {
      summarySpecs.push(asked);
      if (options.summaryError !== undefined) {
        throw options.summaryError;
      }
      return options.summaries ?? null;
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
  return {
    client,
    generated,
    sentPrevious,
    urls,
    summarySpecs,
    get graphCalls(): number {
      return state.graphCalls;
    },
  };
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
function mount(
  client: ApiClient,
  timers?: AskTimers,
  synthesis?: SpeechSynthesisLike | null,
): { container: HTMLElement; done: () => Promise<void> } {
  const container = document.createElement("div");
  document.body.appendChild(container);
  const done = startAsk(container, client, timers, synthesis);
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

/**
 * CV-007 test support: a SpeechRecognition stand-in (happy-dom has none) the
 * tests drive by hand, and a timer pair the countdown runs on.
 */

/** One recognised chunk fed to the mic: its text and whether it is final. */
interface SpeechChunk {
  text: string;
  final: boolean;
}

/** The result-event shape speech.ts reads off the recognition event. */
interface SpeechResultEvent {
  results: {
    length: number;
    [index: number]: {
      isFinal: boolean;
      length: number;
      [index: number]: { transcript: string };
    };
  };
}

/** A recognition instance as the tests see it. */
interface FakeRecognition {
  interimResults: boolean;
  startCount: number;
  stopCount: number;
  onresult: ((event: SpeechResultEvent) => void) | null;
  onerror: ((event: Event) => void) | null;
  onend: (() => void) | null;
}

/**
 * Puts a SpeechRecognition constructor on the window for the duration of a
 * test and records the instances the mic button creates. restore() removes
 * it again, so the button is hidden (as before) for every other test.
 */
function installFakeSpeech(): {
  instances: FakeRecognition[];
  restore: () => void;
} {
  const instances: FakeRecognition[] = [];

  class FakeRecognitionImpl implements FakeRecognition {
    lang = "";
    interimResults = false;
    maxAlternatives = 0;
    startCount = 0;
    stopCount = 0;
    onresult: ((event: SpeechResultEvent) => void) | null = null;
    onerror: ((event: Event) => void) | null = null;
    onend: (() => void) | null = null;
    constructor() {
      instances.push(this);
    }
    start(): void {
      this.startCount += 1;
    }
    stop(): void {
      this.stopCount += 1;
    }
  }

  const scope = window as unknown as { SpeechRecognition?: unknown };
  scope.SpeechRecognition = FakeRecognitionImpl;
  return {
    instances,
    restore: () => {
      delete scope.SpeechRecognition;
    },
  };
}

/** Builds a result event whose entries are the given recognised chunks. */
function speechEvent(chunks: readonly SpeechChunk[]): SpeechResultEvent {
  const list: SpeechResultEvent["results"] = { length: chunks.length };
  chunks.forEach((chunk, index) => {
    list[index] = {
      isFinal: chunk.final,
      length: 1,
      0: { transcript: chunk.text },
    };
  });
  return { results: list };
}

/**
 * The AskTimers of a test clock: scheduled callbacks run only when tick
 * advances the clock, and callbacks a tick itself schedules run within the
 * same tick when they fall inside it.
 */
function fakeTimers(): { timers: AskTimers; tick(ms: number): void } {
  const scheduled = new Map<number, { at: number; callback: () => void }>();
  let now = 0;
  let nextHandle = 1;
  return {
    timers: {
      set: (callback, ms) => {
        const handle = nextHandle;
        nextHandle += 1;
        scheduled.set(handle, { at: now + ms, callback });
        return handle;
      },
      clear: (handle) => {
        scheduled.delete(handle as number);
      },
    },
    tick: (ms) => {
      const target = now + ms;
      for (;;) {
        let dueHandle: number | null = null;
        let dueAt = Infinity;
        for (const [handle, entry] of scheduled) {
          if (entry.at <= target && entry.at < dueAt) {
            dueHandle = handle;
            dueAt = entry.at;
          }
        }
        if (dueHandle === null) {
          break;
        }
        const due = scheduled.get(dueHandle);
        if (due === undefined) {
          break;
        }
        scheduled.delete(dueHandle);
        now = due.at;
        due.callback();
      }
      now = target;
    },
  };
}

/** The countdown's Cancel button of a screen. */
function cancelButton(container: HTMLElement): HTMLElement {
  const found = container.querySelector<HTMLElement>(
    "ui-button[data-action='cancel-generation']",
  );
  assert.ok(found, "the Cancel button is on screen");
  return found;
}

/** The mic button of a screen. */
function micButton(container: HTMLElement): HTMLElement {
  const found = container.querySelector<HTMLElement>(
    "ui-button[data-action='mic']",
  );
  assert.ok(found, "the mic button is on screen");
  return found;
}

/** The current screen status text. */
function statusText(container: HTMLElement): string {
  const status = container.querySelector<HTMLElement>(
    "ui-text[data-info='status']",
  );
  assert.ok(status, "the status line is on screen");
  return status.getAttribute("content") ?? "";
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
  assert.equal(grid.firstElementChild, kpiRow, "the kpi row is the grid's first block");
  assert.deepEqual(
    [...kpiRow.querySelectorAll("[data-widget]")].map((element) =>
      element.getAttribute("data-widget"),
    ),
    ["w1"],
    "only the kpi sits in the first row",
  );
  assert.deepEqual(
    [...grid.children]
      .filter((child) => child.classList.contains("dashboard-row") === false)
      .map((card) => card.getAttribute("data-widget-card")),
    ["w2", "w3", "w4"],
    "charts come before the table",
  );
  assert.deepEqual(widgetIds(container), ["w1", "w2", "w3", "w4"]);
  assert.equal(fake.graphCalls, 1, "the graph is fetched once for the dashboard");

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
  assert.equal(
    table.getAttribute("data-bound-total"),
    "1",
    "the page total is bound so the table can show its row range",
  );
  const columns: unknown = JSON.parse(table.getAttribute("columns") ?? "[]");
  assert.deepEqual(
    columns,
    [
      { field: "id", label: "id", type: "number" },
      { field: "status", label: "status" },
      { field: "amount", label: "amount", type: "number" },
    ],
    "columns are typed from the graph",
  );
});

test("widgets lay out kpis first, then charts, then tables, whatever the spec order", async () => {
  const reordered: DashboardSpec = {
    title: "Out of order",
    widgets: [
      makeWidget({ id: "t1", type: "table", fields: ["id"] }),
      makeWidget({ id: "k1", y: ["count"] }),
      makeWidget({ id: "c1", type: "bar-chart", x: "created_at_month", y: ["sum_amount"] }),
      makeWidget({ id: "c2", type: "line-chart", x: "created_at_month", y: ["count"] }),
      makeWidget({ id: "k2", title: "Second kpi", y: ["sum_amount"] }),
    ],
  };
  const fake = fakeClient(reordered, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.deepEqual(widgetIds(container), ["k1", "k2", "c1", "c2", "t1"]);
  const kpiRow = container.querySelector(".dashboard-row");
  assert.ok(kpiRow);
  assert.deepEqual(
    [...kpiRow.querySelectorAll("[data-widget]")].map((element) =>
      element.getAttribute("data-widget"),
    ),
    ["k1", "k2"],
    "both kpis share the top row",
  );
});

test("a page without a total binds no data-bound-total", async () => {
  const fake = fakeClient(SPEC, {
    responses: async (url) =>
      url.includes("/aggregate")
        ? aggregate(7, 12.5)
        : { items: PAGE.items, total: null, limit: 25, offset: null },
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const table = container.querySelector<HTMLElement>("ui-table[data-widget='w4']");
  assert.ok(table);
  assert.equal(table.getAttribute("data-bound-total"), null);
  assert.equal(table.getAttribute("data-ds-status"), "ready");
});

test("a failed graph fetch still renders the dashboard, with untyped columns", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    graphError: new ApiError(503, "the schema graph is unavailable"),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.equal(errorArea(container).hidden, true, "a missing graph is not a screen error");
  assert.deepEqual(widgetIds(container), ["w1", "w2", "w3", "w4"]);
  const table = container.querySelector<HTMLElement>("ui-table[data-widget='w4']");
  assert.ok(table);
  const columns: unknown = JSON.parse(table.getAttribute("columns") ?? "[]");
  assert.deepEqual(
    columns,
    [
      { field: "id", label: "id" },
      { field: "status", label: "status" },
      { field: "amount", label: "amount" },
    ],
    "without a graph the columns stay plain",
  );
  assert.equal(
    table.getAttribute("data-bound-total"),
    "1",
    "totals still bind without a graph",
  );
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

test("a spec that failed validation shows the friendly heading with the errors one click away", async () => {
  const fake = fakeClient(null, {
    errors: ["widget w1: unknown column 'amount'", "widget w2: unknown entity"],
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "nonsense question");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading, "the banner leads with a plain-language heading");
  assert.equal(
    heading.textContent,
    "Couldn't build a dashboard for that question",
  );
  const advice = area.querySelector<HTMLElement>(".error-advice");
  assert.ok(advice);
  assert.equal(
    advice.textContent,
    "Try rephrasing it, or ask about fewer things at once.",
  );

  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.equal(details.hidden, true, "the technical lines stay hidden at first");
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    ["widget w1: unknown column 'amount'", "widget w2: unknown entity"],
    "one line per validation error",
  );
  const button = area.querySelector<HTMLElement>(
    "ui-button[data-action='show-details']",
  );
  assert.ok(button, "a Show details button reveals them");
  button.click();
  assert.equal(details.hidden, false, "the click reveals the list");
  button.click();
  assert.equal(details.hidden, true, "and hides it again");

  assert.deepEqual(widgetIds(container), [], "no widgets are rendered");
  assert.equal(
    container.querySelectorAll(".dashboard-grid > *").length,
    0,
    "the grid under the banner is empty",
  );
  assert.deepEqual(fake.urls, [], "no widget query runs after a failed generate");
});

test("a validation failure without an error list still shows the friendly heading", async () => {
  const fake = fakeClient(null, { errors: [] });
  const { container, done } = mount(fake.client);

  await ask(container, done, "nonsense question");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading);
  assert.equal(
    heading.textContent,
    "Couldn't build a dashboard for that question",
  );
  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    ["No valid dashboard could be generated for that question."],
    "the old fallback line stands in as the detail",
  );
});

test("a 422 from generate shows the friendly heading and hides the errors until clicked", async () => {
  const errors = ["w1: unknown entity billing:nope", "w2: unknown column 'amount'"];
  const fake = fakeClient(SPEC, {
    generateError: new ApiError(
      422,
      errors.join("; "),
      errors,
      [],
      "The question needs a column this data does not have.",
    ),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by nonsense");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading);
  assert.equal(
    heading.textContent,
    "The question needs a column this data does not have.",
  );
  const advice = area.querySelector<HTMLElement>(".error-advice");
  assert.ok(advice);
  assert.equal(
    advice.textContent,
    "Try rephrasing it, or ask about fewer things at once.",
  );

  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.equal(details.hidden, true, "the errors stay one click away");
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    errors,
  );
  const button = area.querySelector<HTMLElement>(
    "ui-button[data-action='show-details']",
  );
  assert.ok(button);
  assert.equal(button.getAttribute("label"), "Show details");
  button.click();
  assert.equal(details.hidden, false, "the button reveals the error list");
  assert.deepEqual(widgetIds(container), [], "the grid stays empty");
});

test("a 422 whose body carried no errors list falls back to the message", async () => {
  const fake = fakeClient(SPEC, {
    generateError: new ApiError(422, "spec: title is required", []),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by nonsense");

  const area = errorArea(container);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading);
  assert.equal(
    heading.textContent,
    "Couldn't build a dashboard for that question",
  );
  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    ["spec: title is required"],
    "the joined message is shown as a single detail line",
  );
});

test("a 502 from generate shows the model heading with the server message as detail", async () => {
  const fake = fakeClient(SPEC, {
    generateError: new ApiError(502, "LLM chat failed: 503 upstream unavailable"),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const area = errorArea(container);
  assert.equal(area.hidden, false);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading);
  assert.equal(heading.textContent, "The AI model didn't respond");
  assert.equal(
    area.querySelector(".error-advice"),
    null,
    "rephrasing is no advice for a dead model",
  );

  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.equal(details.hidden, true, "the raw server message stays behind the button");
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    ["LLM chat failed: 503 upstream unavailable"],
  );
  const button = area.querySelector<HTMLElement>(
    "ui-button[data-action='show-details']",
  );
  assert.ok(button);
  button.click();
  assert.equal(details.hidden, false);
});

test("error details are rendered as text, never as HTML", async () => {
  const sneaky = '<img src=x onerror="alert(1)">unknown column';
  const fake = fakeClient(SPEC, {
    generateError: new ApiError(422, sneaky, [sneaky]),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const details = errorArea(container).querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  const item = details.querySelector<HTMLElement>("li");
  assert.ok(item);
  assert.equal(item.textContent, sneaky, "the line shows verbatim");
  assert.equal(item.children.length, 0, "no element was built from the text");
  assert.ok(
    item.innerHTML.includes("&lt;img"),
    "the markup reaches the DOM escaped",
  );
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

function newDashboardButton(container: HTMLElement): HTMLElement {
  const found = container.querySelector<HTMLElement>(
    "ui-button[data-action='new-dashboard']",
  );
  assert.ok(found, "the New dashboard button is on screen");
  return found;
}

test("before a dashboard exists the button reads Generate and New dashboard is hidden", () => {
  const fake = fakeClient(SPEC);
  const { container } = mount(fake.client);

  assert.equal(generateButton(container).getAttribute("label"), "Generate");
  assert.equal(newDashboardButton(container).hidden, true);
});

test("after a dashboard the button reads Update dashboard and the next question sends previous", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.equal(generateButton(container).getAttribute("label"), "Update dashboard");
  assert.equal(newDashboardButton(container).hidden, false);
  assert.deepEqual(fake.sentPrevious, [null]);

  await ask(container, done, "add refunds");
  assert.deepEqual(fake.generated, ["revenue by month", "add refunds"]);
  assert.deepEqual(fake.sentPrevious, [null, SPEC], "the follow-up carries the current spec");
  assert.deepEqual(
    widgetIds(container),
    ["w1", "w2", "w3", "w4"],
    "the updated spec replaces the grid",
  );
});

test("New dashboard clears the spec so the next question starts fresh", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");
  newDashboardButton(container).click();
  await done();

  assert.deepEqual(widgetIds(container), [], "the results grid is cleared");
  assert.equal(generateButton(container).getAttribute("label"), "Generate");
  assert.equal(newDashboardButton(container).hidden, true);

  await ask(container, done, "revenue by month");
  assert.deepEqual(fake.sentPrevious, [null, null], "no previous is sent after New dashboard");
});

test("New dashboard during a pending update drops that answer instead of redrawing", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  const original = fake.client.generateDashboard;
  let release: ((result: DashboardResult) => void) | undefined;
  fake.client.generateDashboard = () =>
    new Promise<DashboardResult>((resolve) => {
      release = resolve;
    });

  questionInput(container).value = "add refunds";
  generateButton(container).click();
  assert.equal(generateButton(container).hasAttribute("disabled"), true);

  newDashboardButton(container).click();
  assert.deepEqual(widgetIds(container), [], "the click clears the screen");

  release?.({ spec: SPEC, errors: [], attempts: 1 });
  await done();

  assert.deepEqual(widgetIds(container), [], "the answer of the old dashboard stays dropped");
  assert.equal(generateButton(container).getAttribute("label"), "Generate");
  assert.equal(newDashboardButton(container).hidden, true, "no spec became the current one");
  assert.equal(
    generateButton(container).hasAttribute("disabled"),
    false,
    "the button is usable again",
  );
  assert.equal(fake.urls.length, SPEC.widgets.length, "the dropped answer loads no widgets");

  fake.client.generateDashboard = original;
  await ask(container, done, "revenue by month");
  assert.deepEqual(
    fake.sentPrevious,
    [null, null],
    "the next question is new again, not a follow-up of the discarded dashboard",
  );
});

test("New dashboard while the new spec renders leaves no dashboard to update", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  let release: ((value: DashboardSummaries | null) => void) | undefined;
  fake.client.summarizeDashboard = () =>
    new Promise<DashboardSummaries | null>((resolve) => {
      release = resolve;
    });

  questionInput(container).value = "make it quarterly";
  generateButton(container).click();
  await new Promise<void>((resolve) => {
    setTimeout(resolve, 0);
  });
  assert.deepEqual(
    widgetIds(container),
    ["w1", "w2", "w3", "w4"],
    "the updated spec is already on screen, still waiting for its summaries",
  );

  newDashboardButton(container).click();
  release?.(null);
  await done();

  assert.deepEqual(widgetIds(container), [], "the discarded dashboard does not come back");
  assert.equal(generateButton(container).getAttribute("label"), "Generate");
  assert.equal(
    newDashboardButton(container).hidden,
    true,
    "its spec is not offered as the one to update",
  );
});

test("New dashboard while the graph fetches never redraws the cleared screen", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  let releaseGraph: ((graph: SchemaGraph) => void) | undefined;
  fake.client.getGraph = () =>
    new Promise<SchemaGraph>((resolve) => {
      releaseGraph = resolve;
    });

  questionInput(container).value = "make it quarterly";
  generateButton(container).click();
  await new Promise<void>((resolve) => {
    setTimeout(resolve, 0);
  });

  newDashboardButton(container).click();
  releaseGraph?.(GRAPH);
  await done();

  assert.deepEqual(
    widgetIds(container),
    [],
    "the stale spec is dropped before it reaches the cleared screen",
  );
  assert.equal(
    fake.urls.length,
    SPEC.widgets.length,
    "the dropped dashboard loads no widgets",
  );
  assert.equal(
    newDashboardButton(container).hidden,
    true,
    "its spec is not offered as the one to update",
  );
});

test("a failed follow-up clears the dashboard and resets the controls", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  const original = fake.client.generateDashboard;
  let failNext = true;
  fake.client.generateDashboard = async (question, previous) => {
    if (failNext) {
      failNext = false;
      throw new ApiError(502, "LLM chat failed");
    }
    return original(question, previous);
  };

  await ask(container, done, "add refunds");

  const area = errorArea(container);
  const heading = area.querySelector<HTMLElement>(".error-heading");
  assert.ok(heading);
  assert.equal(
    heading.textContent,
    "The AI model didn't respond",
    "the failed 502 follow-up leads with the friendly heading",
  );
  const details = area.querySelector<HTMLElement>(".error-details");
  assert.ok(details);
  assert.deepEqual(
    [...details.querySelectorAll("li")].map((item) => item.textContent),
    ["LLM chat failed"],
  );
  assert.deepEqual(widgetIds(container), [], "the old dashboard is cleared with the failure");
  assert.equal(generateButton(container).getAttribute("label"), "Generate");
  assert.equal(newDashboardButton(container).hidden, true);

  await ask(container, done, "add refunds again");
  assert.equal(
    fake.sentPrevious[fake.sentPrevious.length - 1],
    null,
    "the next question starts fresh again",
  );
});

/** The ui-card of one spec widget id. */
function cardFor(container: HTMLElement, id: string): HTMLElement {
  const card = container.querySelector<HTMLElement>(`ui-card[data-widget-card='${id}']`);
  assert.ok(card, `the card of widget ${id} is on screen`);
  return card;
}

test("summary text renders under its widget, with a Facts button toggling the facts", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: {
      summaries: {
        w1: {
          text: "Invoice count reached 7.",
          facts: [{ name: "value", label: null, value: 7 }],
        },
        w2: {
          text: "Revenue peaked in March 2026.",
          facts: [
            { name: "sum_amount_highest", label: "Mar 2026", value: 2104331.2 },
            { name: "sum_amount_total", label: null, value: 8420000 },
          ],
        },
      },
    },
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.equal(fake.summarySpecs.length, 1, "the screen asks for summaries once");
  assert.equal(fake.summarySpecs[0], SPEC, "the current spec is what gets summarized");

  const area = cardFor(container, "w2").querySelector<HTMLElement>("[data-summary]");
  assert.ok(area, "the summary area is on the card");
  assert.equal(area.hidden, false);
  const text = area.querySelector<HTMLElement>("ui-text.widget-summary-text");
  assert.ok(text, "the summary paragraph sits under the widget");
  assert.equal(text.getAttribute("content"), "Revenue peaked in March 2026.");

  const list = area.querySelector<HTMLElement>(".widget-facts");
  assert.ok(list, "the facts list is on the card");
  assert.equal(list.hidden, true, "the list starts hidden behind the button");
  assert.deepEqual(
    [...list.querySelectorAll("li")].map((item) => item.textContent),
    ["Highest: Mar 2026 — $2,104,331.20", "Total: $8,420,000.00"],
    "each fact is one readable line in the widget's own format",
  );

  const card = cardFor(container, "w2");
  const button = card.querySelector<HTMLElement>("ui-button[data-action='show-facts']");
  assert.ok(button, "a Facts button toggles the list");
  assert.equal(
    button.parentElement?.classList.contains("widget-footer"),
    true,
    "the Facts button sits in the footer row with Show query",
  );
  button.click();
  assert.equal(list.hidden, false, "Facts shows the list");
  button.click();
  assert.equal(list.hidden, true, "Facts hides it again");

  const w1Text = cardFor(container, "w1").querySelector("ui-text.widget-summary-text");
  assert.ok(w1Text, "every widget gets its own summary");
  assert.equal(w1Text.getAttribute("content"), "Invoice count reached 7.");
});

test("a dropped summary text falls back to the facts list", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: {
      summaries: {
        w1: { text: null, facts: [{ name: "value", label: null, value: 7 }] },
      },
    },
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const area = cardFor(container, "w1").querySelector<HTMLElement>("[data-summary]");
  assert.ok(area);
  assert.equal(area.hidden, false);
  assert.equal(
    area.querySelector("ui-text.widget-summary-text"),
    null,
    "there is no text to show",
  );
  assert.equal(
    cardFor(container, "w1").querySelector("ui-button[data-action='show-facts']"),
    null,
    "a visible list needs no toggle button",
  );
  const list = area.querySelector<HTMLElement>(".widget-facts");
  assert.ok(list);
  assert.equal(list.hidden, false, "the facts stand in for the text directly");
  assert.deepEqual(
    [...list.querySelectorAll("li")].map((item) => item.textContent),
    ["Value: 7"],
  );

  const other = cardFor(container, "w2").querySelector<HTMLElement>("[data-summary]");
  assert.ok(other);
  assert.equal(other.hidden, true, "a widget with no summary entry shows nothing");
});

test("summaries off (null) leaves the widgets with no summary and no error", async () => {
  // The client resolves a 404 to null; that is the default of this fake.
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.equal(fake.summarySpecs.length, 1, "the screen still asks once");
  assert.equal(errorArea(container).hidden, true, "summaries being off is not an error");
  const areas = container.querySelectorAll<HTMLElement>("[data-summary]");
  assert.equal(areas.length, SPEC.widgets.length);
  for (const area of areas) {
    assert.equal(area.hidden, true, "no summary block stays visible");
    assert.equal(area.childElementCount, 0, "the pending note is cleared");
  }
  const kpi = container.querySelector<HTMLElement>("ui-kpi[data-widget='w1']");
  assert.equal(kpi?.getAttribute("data-ds-status"), "ready", "the widgets keep their data");
});

test("a summary failure notes every widget and never hides its chart", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaryError: new ApiError(502, "Widget query failed"),
  });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  assert.equal(errorArea(container).hidden, true, "the note stays off the screen banner");
  const notes = container.querySelectorAll<HTMLElement>("ui-text.widget-summary-failure");
  assert.equal(notes.length, SPEC.widgets.length, "one muted note per widget");
  assert.equal(notes[0].getAttribute("content"), "Summary unavailable: Widget query failed");

  const chart = container.querySelector<HTMLElement>("ui-bar-chart[data-widget='w2']");
  assert.ok(chart);
  assert.equal(chart.getAttribute("data-ds-status"), "ready", "the chart keeps its data");
});

test("cards show Writing summaries… while the summary call is in flight", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  let release: ((value: DashboardSummaries | null) => void) | undefined;
  fake.client.summarizeDashboard = () =>
    new Promise<DashboardSummaries | null>((resolve) => {
      release = resolve;
    });
  const { container, done } = mount(fake.client);

  questionInput(container).value = "revenue by month";
  generateButton(container).click();
  // Let the generate and widget-load chains drain; the summary call is held.
  await new Promise<void>((resolve) => {
    setTimeout(resolve, 0);
  });

  const pending = container.querySelectorAll<HTMLElement>("ui-text.widget-summary-pending");
  assert.equal(pending.length, SPEC.widgets.length, "every card waits with a note");
  assert.equal(pending[0].getAttribute("content"), "Writing summaries…");

  release?.(null);
  await done();
  assert.equal(
    container.querySelectorAll("ui-text.widget-summary-pending").length,
    0,
    "the notes are cleared once the call returns",
  );
});

/** CV-006: SPEC carrying the interpretation an answer may deliver with it. */
function interpretedSpec(interpretation: DashboardInterpretation): DashboardSpec {
  return { ...SPEC, interpretation };
}

test("the interpretation shows above the widgets: restated, filter and breakdown badges, assumptions", async () => {
  const spec = interpretedSpec({
    restated: "Paid revenue per month since January 2026",
    measure: "sum of amount",
    from: "billing:invoices",
    filters: ["status is paid", "created on or after 2026-01-01"],
    breakdown: "by month",
    assumptions: ["revenue means paid invoices", "2026 means this year"],
  });
  const fake = fakeClient(spec, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const panel = container.querySelector<HTMLElement>("[data-interpreted]");
  assert.ok(panel, "the 'I understood' panel is on screen");
  assert.equal(panel.hidden, false);

  const restated = panel.querySelector<HTMLElement>(".interpreted-restated");
  assert.ok(restated);
  assert.equal(
    restated.textContent,
    "I understood: Paid revenue per month since January 2026",
    "the panel leads with the restated question",
  );

  const badges = [...panel.querySelectorAll<HTMLElement>("ui-badge")];
  assert.deepEqual(
    badges.map((badge) => badge.getAttribute("data-badge")),
    ["filter", "filter", "breakdown"],
  );
  assert.deepEqual(
    badges.map((badge) => badge.getAttribute("label")),
    ["status is paid", "created on or after 2026-01-01", "by month"],
    "one badge per filter, then the breakdown",
  );
  for (const badge of badges) {
    assert.equal(badge.getAttribute("tone"), "neutral");
    assert.equal(badge.getAttribute("variant"), "outline");
  }

  const assumptions = panel.querySelector<HTMLElement>(".interpreted-assumptions");
  assert.ok(assumptions, "the assumptions form a list");
  assert.ok(
    (assumptions.textContent ?? "").startsWith("Assuming:"),
    "the list starts with 'Assuming:'",
  );
  assert.deepEqual(
    [...assumptions.querySelectorAll("li")].map((item) => item.textContent),
    ["revenue means paid invoices", "2026 means this year"],
  );

  const grid = container.querySelector(".dashboard-grid");
  assert.ok(grid);
  assert.equal(panel.nextElementSibling, grid, "the panel sits above the widget grid");
});

test("interpretation text reaches the DOM as text, never as HTML", async () => {
  const sneaky = '<img src=x onerror="alert(1)">paid invoices';
  const spec = interpretedSpec({
    restated: sneaky,
    measure: null,
    from: null,
    filters: [sneaky],
    breakdown: sneaky,
    assumptions: [sneaky],
  });
  const fake = fakeClient(spec, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const panel = container.querySelector<HTMLElement>("[data-interpreted]");
  assert.ok(panel);
  const restated = panel.querySelector<HTMLElement>(".interpreted-restated");
  assert.ok(restated);
  assert.equal(restated.textContent, `I understood: ${sneaky}`, "shown verbatim");
  assert.equal(restated.children.length, 1, "only the label span was built");
  assert.equal(panel.querySelector("img"), null, "no element was built from the text");

  const item = panel.querySelector<HTMLElement>(".interpreted-assumptions li");
  assert.ok(item);
  assert.equal(item.textContent, sneaky);
  assert.ok(
    item.innerHTML.includes("&lt;img"),
    "the markup reaches the DOM escaped",
  );

  const badge = panel.querySelector<HTMLElement>("ui-badge[data-badge='filter']");
  assert.ok(badge);
  assert.equal(
    badge.getAttribute("label"),
    sneaky,
    "badge text goes in as the label attribute",
  );
});

test("a spec without an interpretation keeps the panel hidden", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");

  const panel = container.querySelector<HTMLElement>("[data-interpreted]");
  assert.ok(panel, "the panel is in the layout");
  assert.equal(panel.hidden, true, "nothing to show means nothing on screen");
  assert.equal(panel.childElementCount, 0);
  assert.deepEqual(
    widgetIds(container),
    ["w1", "w2", "w3", "w4"],
    "the widgets render as before",
  );
});

test("a follow-up replaces the interpretation with the updated one", async () => {
  const first = interpretedSpec({
    restated: "Paid revenue per month",
    measure: null,
    from: null,
    filters: ["status is paid"],
    breakdown: "by month",
    assumptions: [],
  });
  const second = interpretedSpec({
    restated: "Paid revenue per quarter",
    measure: null,
    from: null,
    filters: ["status is paid", "created in 2026"],
    breakdown: "by quarter",
    assumptions: ["quarter means calendar quarter"],
  });
  const fake = fakeClient(first, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);

  await ask(container, done, "revenue by month");
  assert.equal(
    container.querySelector<HTMLElement>(".interpreted-restated")?.textContent,
    "I understood: Paid revenue per month",
  );
  assert.equal(
    container.querySelector(".interpreted-assumptions"),
    null,
    "no assumptions means no list",
  );

  const original = fake.client.generateDashboard;
  fake.client.generateDashboard = async (question, previous) => {
    await original(question, previous);
    return { spec: second, errors: [], attempts: 1 };
  };
  await ask(container, done, "make it quarterly");

  const panels = container.querySelectorAll("[data-interpreted]");
  assert.equal(panels.length, 1, "the answer replaces the panel, not stacks a second");
  const panel = panels[0] as HTMLElement;
  assert.equal(panel.hidden, false);
  assert.equal(
    panel.querySelector<HTMLElement>(".interpreted-restated")?.textContent,
    "I understood: Paid revenue per quarter",
    "the restatement is the updated one",
  );
  assert.deepEqual(
    [...panel.querySelectorAll<HTMLElement>("ui-badge")].map((badge) =>
      badge.getAttribute("label"),
    ),
    ["status is paid", "created in 2026", "by quarter"],
    "the badges are the updated filters and breakdown",
  );
  assert.deepEqual(
    [...panel.querySelectorAll<HTMLElement>(".interpreted-assumptions li")].map(
      (item) => item.textContent,
    ),
    ["quarter means calendar quarter"],
    "the follow-up's assumptions now show",
  );
});

// CV-007: a spoken question appears on screen and waits a countdown before
// it generates, so mistakes can be fixed first.

test("a spoken question streams interim text, counts down, then generates as a follow-up", async () => {
  const speech = installFakeSpeech();
  const clock = fakeTimers();
  try {
    const fake = fakeClient(SPEC, { responses: defaultResponses() });
    const { container, done } = mount(fake.client, clock.timers);
    await ask(container, done, "revenue by month");
    assert.deepEqual(fake.sentPrevious, [null]);

    micButton(container).click();
    const recognition = speech.instances[0];
    assert.ok(recognition, "clicking the mic starts recognition");
    assert.equal(recognition.startCount, 1);
    assert.equal(recognition.interimResults, true, "interim results are requested");
    assert.equal(
      micButton(container).getAttribute("label"),
      "Listening…",
      "the button reads Listening… while listening",
    );

    recognition.onresult?.(speechEvent([{ text: "add refunds ", final: false }]));
    assert.equal(
      questionInput(container).value,
      "add refunds",
      "words appear in the box while speaking",
    );
    assert.deepEqual(fake.generated, ["revenue by month"], "interim text never generates");
    assert.equal(cancelButton(container).hidden, true, "no countdown before the final result");

    recognition.onresult?.(speechEvent([{ text: "add refunds by month", final: true }]));
    assert.equal(questionInput(container).value, "add refunds by month");
    assert.equal(statusText(container), "Generating in 3…", "the transcript waits, not fires");
    assert.equal(cancelButton(container).hidden, false, "Cancel is offered next to it");
    assert.equal(cancelButton(container).getAttribute("variant"), "ghost");
    assert.deepEqual(fake.generated, ["revenue by month"], "nothing is sent yet");

    clock.tick(1000);
    assert.equal(statusText(container), "Generating in 2…", "it counts down each second");
    clock.tick(1000);
    assert.equal(statusText(container), "Generating in 1…");
    assert.deepEqual(fake.generated, ["revenue by month"]);

    clock.tick(1000);
    await done();
    assert.deepEqual(
      fake.generated,
      ["revenue by month", "add refunds by month"],
      "generation starts at zero",
    );
    assert.deepEqual(
      fake.sentPrevious,
      [null, SPEC],
      "the spoken question updates the dashboard, like the button",
    );
    assert.equal(cancelButton(container).hidden, true, "Cancel is gone once it fired");
    assert.equal(statusText(container), "", "the countdown note is cleared");

    recognition.onend?.();
    assert.equal(
      micButton(container).getAttribute("label"),
      "🎤 Speak",
      "recognition ending restores the idle label",
    );
  } finally {
    speech.restore();
  }
});

test("pressing the mic again stops listening, and the final transcript still counts down", async () => {
  const speech = installFakeSpeech();
  const clock = fakeTimers();
  try {
    const fake = fakeClient(SPEC, { responses: defaultResponses() });
    const { container, done } = mount(fake.client, clock.timers);

    micButton(container).click();
    const recognition = speech.instances[0];
    assert.ok(recognition);
    assert.equal(micButton(container).getAttribute("label"), "Listening…");

    micButton(container).click();
    assert.equal(recognition.stopCount, 1, "the second press stops recognition");
    assert.equal(
      micButton(container).getAttribute("label"),
      "🎤 Speak",
      "the button reads idle again right away",
    );

    // The browser delivers the final result after stop(), and the countdown runs.
    recognition.onresult?.(speechEvent([{ text: "revenue by month", final: true }]));
    assert.equal(questionInput(container).value, "revenue by month");
    assert.equal(statusText(container), "Generating in 3…");
    clock.tick(3000);
    await done();
    assert.deepEqual(fake.generated, ["revenue by month"]);
  } finally {
    speech.restore();
  }
});

test("typing in the question box stops the countdown and leaves the text for editing", async () => {
  const speech = installFakeSpeech();
  const clock = fakeTimers();
  try {
    const fake = fakeClient(SPEC, { responses: defaultResponses() });
    const { container } = mount(fake.client, clock.timers);

    micButton(container).click();
    const recognition = speech.instances[0];
    assert.ok(recognition);
    recognition.onresult?.(speechEvent([{ text: "revenue by month", final: true }]));
    assert.equal(statusText(container), "Generating in 3…");

    clock.tick(1000);
    questionInput(container).value = "revenue by quarter";
    questionInput(container).dispatchEvent(new Event("input", { bubbles: true }));
    assert.equal(statusText(container), "", "the countdown note is gone");
    assert.equal(cancelButton(container).hidden, true, "Cancel disappears with it");

    clock.tick(10_000);
    assert.deepEqual(fake.generated, [], "no generate ever fires");
    assert.equal(
      questionInput(container).value,
      "revenue by quarter",
      "the corrected text stays put",
    );
  } finally {
    speech.restore();
  }
});

test("focusing the question box stops the countdown too", async () => {
  const speech = installFakeSpeech();
  const clock = fakeTimers();
  try {
    const fake = fakeClient(SPEC, { responses: defaultResponses() });
    const { container } = mount(fake.client, clock.timers);

    micButton(container).click();
    const recognition = speech.instances[0];
    assert.ok(recognition);
    recognition.onresult?.(speechEvent([{ text: "revenue by month", final: true }]));
    assert.equal(statusText(container), "Generating in 3…");

    questionInput(container).dispatchEvent(new Event("focus", { bubbles: true }));
    assert.equal(statusText(container), "");
    assert.equal(cancelButton(container).hidden, true);
    clock.tick(10_000);
    assert.deepEqual(fake.generated, [], "the countdown is really dead");
    assert.equal(questionInput(container).value, "revenue by month");
  } finally {
    speech.restore();
  }
});

test("the Cancel button stops the countdown and leaves the transcript for editing", async () => {
  const speech = installFakeSpeech();
  const clock = fakeTimers();
  try {
    const fake = fakeClient(SPEC, { responses: defaultResponses() });
    const { container } = mount(fake.client, clock.timers);

    micButton(container).click();
    const recognition = speech.instances[0];
    assert.ok(recognition);
    recognition.onresult?.(speechEvent([{ text: "revenue by month", final: true }]));
    assert.equal(statusText(container), "Generating in 3…");

    clock.tick(1000);
    cancelButton(container).click();
    assert.equal(statusText(container), "", "the countdown note is gone");
    assert.equal(cancelButton(container).hidden, true, "and the button with it");

    clock.tick(10_000);
    assert.deepEqual(fake.generated, [], "nothing generates after Cancel");
    assert.equal(
      questionInput(container).value,
      "revenue by month",
      "the transcript is kept for editing",
    );
  } finally {
    speech.restore();
  }
});

/**
 * CV-008 test support: a SpeechSynthesis stand-in (happy-dom has none) that
 * records what was spoken and keeps the line busy until it is cancelled.
 */
function fakeSynthesis(): {
  synthesis: SpeechSynthesisLike;
  spoken: string[];
  readonly cancelCount: number;
} {
  const spoken: string[] = [];
  const counts = { cancelCount: 0 };
  let reading = false;
  const synthesis: SpeechSynthesisLike = {
    get speaking(): boolean {
      return reading;
    },
    get pending(): boolean {
      return false;
    },
    speak: (utterance): void => {
      spoken.push(utterance.text);
      reading = true;
    },
    cancel: (): void => {
      counts.cancelCount += 1;
      reading = false;
    },
  };
  return {
    synthesis,
    spoken,
    get cancelCount(): number {
      return counts.cancelCount;
    },
  };
}

/** Summaries for SPEC: w1 and w2 speak, w3 was dropped, w4 says nothing. */
const READABLE_SUMMARIES: DashboardSummaries = {
  summaries: {
    w1: { text: "Invoice count is 7.", facts: [] },
    w2: { text: "Revenue peaks at 12.50 dollars.", facts: [] },
    w3: { text: null, facts: [] },
    w4: { text: "   ", facts: [] },
  },
};

/** The read-aloud button of a screen, if it is on screen at all. */
function readAloudButton(container: HTMLElement): HTMLElement | null {
  return container.querySelector<HTMLElement>(
    "ui-button[data-action='read-aloud']",
  );
}

test("CV-008: the Read aloud button speaks the title and the shown summaries", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: READABLE_SUMMARIES,
  });
  const speech = fakeSynthesis();
  const { container, done } = mount(fake.client, undefined, speech.synthesis);

  await ask(container, done, "revenue by month");

  const button = readAloudButton(container);
  assert.ok(button, "a runtime with synthesis gets the button");
  assert.equal(button.hidden, false, "summaries are on screen, so it reads");
  assert.ok(
    button.parentElement?.querySelector(".dashboard-title"),
    "it sits in the title row, next to the dashboard title",
  );

  button.click();
  assert.deepEqual(
    speech.spoken,
    [
      "Revenue overview. Invoice count is 7. Revenue peaks at 12.50 dollars.",
    ],
    "the dropped w3 and blank w4 summaries are not read",
  );
  assert.equal(button.getAttribute("label"), "Stop", "while speaking it offers to stop");
});

test("CV-008: without a speech synthesis there is no Read aloud button", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: READABLE_SUMMARIES,
  });
  const { container, done } = mount(fake.client, undefined, null);

  await ask(container, done, "revenue by month");

  assert.equal(readAloudButton(container), null);
});

test("CV-008: the button stays hidden until a summary is on screen", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const speech = fakeSynthesis();
  const { container, done } = mount(fake.client, undefined, speech.synthesis);

  await ask(container, done, "revenue by month");

  const button = readAloudButton(container);
  assert.ok(button, "synthesis is available, so the button exists");
  assert.equal(
    button.hidden,
    true,
    "but summaries are off, so there is nothing to read",
  );
});

test("CV-008: pressing Stop cancels the reading", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: READABLE_SUMMARIES,
  });
  const speech = fakeSynthesis();
  const { container, done } = mount(fake.client, undefined, speech.synthesis);
  await ask(container, done, "revenue by month");

  const button = readAloudButton(container);
  assert.ok(button);
  button.click();
  assert.equal(speech.spoken.length, 1);

  button.click();
  assert.equal(speech.cancelCount, 1, "the second press stops the speech");
  assert.equal(speech.spoken.length, 1, "and does not start a new reading");
  assert.equal(button.getAttribute("label"), "Read aloud");
});

test("CV-008: a new dashboard cancels the reading in progress", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: READABLE_SUMMARIES,
  });
  const speech = fakeSynthesis();
  const { container, done } = mount(fake.client, undefined, speech.synthesis);
  await ask(container, done, "revenue by month");

  const button = readAloudButton(container);
  assert.ok(button);
  button.click();

  newDashboardButton(container).click();
  await done();
  assert.equal(speech.cancelCount, 1, "clearing the dashboard stops the speech");

  const fresh = readAloudButton(container);
  assert.equal(fresh, null, "the cleared screen has nothing to read");
});

test("CV-008: a new question stops the reading before its answer arrives", async () => {
  const fake = fakeClient(SPEC, {
    responses: defaultResponses(),
    summaries: READABLE_SUMMARIES,
  });
  const speech = fakeSynthesis();
  const { container, done } = mount(fake.client, undefined, speech.synthesis);
  await ask(container, done, "revenue by month");

  const button = readAloudButton(container);
  assert.ok(button);
  button.click();
  assert.equal(speech.spoken.length, 1, "the old dashboard is being read aloud");

  // Hold the new answer back: the cancel must not wait for the request or
  // the follow-up graph fetch — a slow generation must not keep speaking.
  let release: () => void = () => {};
  const blocked = new Promise<void>((resolve) => {
    release = resolve;
  });
  const answer = fake.client.generateDashboard;
  fake.client.generateDashboard = async (question, previous) => {
    await blocked;
    return answer.call(fake.client, question, previous);
  };

  questionInput(container).value = "top customers";
  generateButton(container).click();
  assert.equal(
    speech.cancelCount,
    1,
    "the reading stops as soon as the new question is asked",
  );

  release();
  await done();
});

test("CV-008: with the window offering speechSynthesis, startAsk wires it up by itself", async () => {
  // The real browser path: startAsk is called without an injected synthesis
  // and reads window.speechSynthesis, exactly as main.ts does.
  const scope = window as unknown as { speechSynthesis?: SpeechSynthesisLike };
  const speech = fakeSynthesis();
  scope.speechSynthesis = speech.synthesis;
  try {
    const fake = fakeClient(SPEC, {
      responses: defaultResponses(),
      summaries: READABLE_SUMMARIES,
    });
    const { container, done } = mount(fake.client);
    await ask(container, done, "revenue by month");

    const button = readAloudButton(container);
    assert.ok(button, "the browser's synthesis means the button is on screen");
    assert.equal(button.hidden, false);
    button.click();
    assert.equal(speech.spoken.length, 1, "the dashboard is read aloud");
  } finally {
    delete scope.speechSynthesis;
  }
});

// CV-009: clicking a bar or a line-chart point drills into that item through
// the same follow-up path as the Update dashboard button.

/**
 * Dispatches what the vendored interactive charts dispatch: a bubbling,
 * composed point-click CustomEvent on the chart element with the point detail.
 */
function clickPoint(
  chart: HTMLElement,
  detail: { label: string; category?: string },
): void {
  chart.dispatchEvent(
    new CustomEvent("point-click", {
      bubbles: true,
      composed: true,
      detail: {
        category: detail.category ?? "",
        label: detail.label,
        field: "sum_amount",
        value: 2104331.2,
        index: 2,
      },
    }),
  );
}

test("CV-009: a bar click puts the drill question in the box and follows up on the current spec", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  const chart = container.querySelector<HTMLElement>(
    "ui-bar-chart[data-widget='w2']",
  );
  assert.ok(chart, "the bar chart is on screen");
  clickPoint(chart, { label: "Mar 2026", category: "2026-03" });

  assert.equal(
    questionInput(container).value,
    "Break down Revenue by month for Mar 2026",
    "the click builds the drill question from the widget title and the label",
  );
  await done();

  assert.deepEqual(
    fake.generated,
    ["revenue by month", "Break down Revenue by month for Mar 2026"],
    "the drill question runs as a generation",
  );
  assert.deepEqual(
    fake.sentPrevious,
    [null, SPEC],
    "it is sent as a follow-up, exactly like the Update dashboard button",
  );
  assert.equal(
    fake.summarySpecs.length,
    2,
    "the summary pass runs again for the drilled dashboard",
  );
  assert.deepEqual(
    widgetIds(container),
    ["w1", "w2", "w3", "w4"],
    "the answer replaces the dashboard",
  );
});

test("CV-009: a line-chart click with no label falls back to the raw category, and an empty detail drills nothing", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  const bar = container.querySelector<HTMLElement>(
    "ui-bar-chart[data-widget='w2']",
  );
  assert.ok(bar);
  clickPoint(bar, { label: "  ", category: "" });
  assert.equal(fake.generated.length, 1, "a detail without any text is ignored");
  assert.equal(
    questionInput(container).value,
    "revenue by month",
    "the box keeps the previous question",
  );

  const line = container.querySelector<HTMLElement>(
    "ui-line-chart[data-widget='w3']",
  );
  assert.ok(line, "the line chart is on screen");
  clickPoint(line, { label: "", category: "2026-04" });
  await done();

  assert.deepEqual(
    fake.generated,
    ["revenue by month", "Break down Count trend for 2026-04"],
    "the empty axis label falls back to the raw category",
  );
});

test("CV-009: clicks while a dashboard is being built are ignored and work again once it is up", async () => {
  const fake = fakeClient(SPEC, { responses: defaultResponses() });
  const { container, done } = mount(fake.client);
  await ask(container, done, "revenue by month");

  const chart = container.querySelector<HTMLElement>(
    "ui-bar-chart[data-widget='w2']",
  );
  assert.ok(chart);

  // Hold the follow-up's answer back: the dashboard is being built again.
  const original = fake.client.generateDashboard;
  let releaseGenerate: ((result: DashboardResult) => void) | undefined;
  const held: { question: string; previous: DashboardSpec | null }[] = [];
  fake.client.generateDashboard = (question, previous) => {
    held.push({ question, previous: previous ?? null });
    return new Promise<DashboardResult>((resolve) => {
      releaseGenerate = resolve;
    });
  };

  questionInput(container).value = "top customers";
  generateButton(container).click();
  assert.equal(held.length, 1, "the held-up follow-up is in flight");

  clickPoint(chart, { label: "Mar 2026", category: "2026-03" });
  assert.equal(
    questionInput(container).value,
    "top customers",
    "the ignored click does not overwrite the question box",
  );
  assert.equal(held.length, 1, "no second request is queued while the dashboard builds");

  releaseGenerate?.({ spec: SPEC, errors: [], attempts: 1 });
  await done();
  assert.deepEqual(
    held,
    [{ question: "top customers", previous: SPEC }],
    "the held question itself ran as the follow-up on the current spec",
  );
  fake.client.generateDashboard = original;

  // With the new dashboard on screen, a click drills again.
  const fresh = container.querySelector<HTMLElement>(
    "ui-bar-chart[data-widget='w2']",
  );
  assert.ok(fresh, "the redrawn chart is on screen");
  clickPoint(fresh, { label: "Apr 2026", category: "2026-04" });
  await done();
  assert.deepEqual(
    fake.generated,
    ["revenue by month", "Break down Revenue by month for Apr 2026"],
    "clicks are live again once generation finished",
  );
  assert.deepEqual(
    fake.sentPrevious,
    [null, SPEC],
    "the new drill follows up on the current spec",
  );
});
