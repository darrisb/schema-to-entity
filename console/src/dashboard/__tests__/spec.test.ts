import test from "node:test";
import assert from "node:assert/strict";
import type { DashboardWidget } from "../../api/types.js";
import { widgetRows, widgetUrl } from "../spec.js";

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

test("an aggregate widget URL carries the bucket group, metrics, filters and limit", () => {
  const widget = makeWidget({
    type: "bar-chart",
    title: "Revenue by month",
    entity: "billing:invoices",
    groupBy: ["created_at:month"],
    metrics: ["sum:amount", "count"],
    filters: { "eq.status": "paid", "gte.created_at": "2026-01-01" },
    sort: "created_at_month",
    limit: 24,
    x: "created_at_month",
    y: ["sum_amount"],
    format: "currency",
  });

  assert.equal(
    widgetUrl(widget),
    "/api/data/billing/invoices/aggregate"
      + "?group=created_at%3Amonth"
      + "&metric=sum%3Aamount%2Ccount"
      + "&eq.status=paid"
      + "&gte.created_at=2026-01-01"
      + "&sort=created_at_month"
      + "&limit=24",
  );
});

test("a table widget URL carries the fields and defaults the limit to 25", () => {
  const widget = makeWidget({
    type: "table",
    title: "Recent invoices",
    entity: "billing:invoices",
    filters: { "eq.status": "paid" },
    fields: ["id", "status", "amount"],
    sort: "created_at",
  });

  assert.equal(
    widgetUrl(widget),
    "/api/data/billing/invoices"
      + "?fields=id%2Cstatus%2Camount"
      + "&eq.status=paid"
      + "&sort=created_at"
      + "&limit=25",
  );
});

test("a table widget keeps the limit the spec names", () => {
  const widget = makeWidget({
    type: "table",
    entity: "demo:users",
    fields: ["id"],
    limit: 10,
  });

  assert.match(widgetUrl(widget), /[?&]limit=10/);
});

test("source and entity path segments with special characters are encoded", () => {
  const widget = makeWidget({
    entity: "my source:my entity",
    metrics: ["count"],
    y: ["count"],
  });

  assert.equal(widgetUrl(widget), "/api/data/my%20source/my%20entity/aggregate?metric=count");
});

test("a kpi widget without groupBy, sort or limit gets a bare aggregate URL", () => {
  const widget = makeWidget({ metrics: ["count"], y: ["count"] });

  assert.equal(widgetUrl(widget), "/api/data/demo/users/aggregate?metric=count");
});

test("widgetRows returns AggregateResult.rows for aggregate widgets", () => {
  const widget = makeWidget({ metrics: ["count"], y: ["count"] });
  const response = {
    groups: [],
    metrics: ["count"],
    rows: [{ count: 3 }, { count: 5 }],
  };

  assert.deepEqual(widgetRows(widget, response), [{ count: 3 }, { count: 5 }]);
});

test("widgetRows returns DataPage.items for table widgets", () => {
  const widget = makeWidget({ type: "table", fields: ["id", "status"] });
  const response = {
    items: [{ id: 1, status: "paid" }],
    total: 1,
    limit: 25,
    offset: null,
  };

  assert.deepEqual(widgetRows(widget, response), [{ id: 1, status: "paid" }]);
});

test("widgetRows rejects a response that does not match the widget kind", () => {
  const aggregate = makeWidget({ metrics: ["count"], y: ["count"] });
  const page = { items: [], total: 0, limit: 25, offset: null };
  const aggregateResult = { groups: [], metrics: [], rows: [] };

  assert.throws(
    () => widgetRows(aggregate, page),
    /needs an aggregate response/,
  );
  assert.throws(
    () => widgetRows(makeWidget({ type: "table", fields: ["id"] }), aggregateResult),
    /needs a data page response/,
  );
});
