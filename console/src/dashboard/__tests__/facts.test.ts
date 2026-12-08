import test from "node:test";
import assert from "node:assert/strict";
import { installDom } from "../../test-support/dom.js";
import type { WidgetFact } from "../../api/types.js";
import {
  fallbackFormatValue,
  formatFact,
  loadValueFormatter,
} from "../facts.js";

installDom();

// CV-004: formatFact formats widget-formatted numbers through the library's
// formatValue, which extends HTMLElement at import time and so is only safe
// once installDom() has run; the screen loads it the same way before it
// draws any summary.
await loadValueFormatter();

/** One fact as the API delivers it: machine name, optional label, number. */
function fact(name: string, label: string | null, value: number): WidgetFact {
  return { name, label, value };
}

test("money facts follow the widget's currency format", () => {
  assert.equal(
    formatFact(fact("sum_amount_total", null, 40666508.72), "currency"),
    "Total: $40,666,508.72",
  );
  assert.equal(
    formatFact(fact("value", null, 1250.5), "currency"),
    "Value: $1,250.50",
  );
});

test("number facts group and keep at most two decimals", () => {
  assert.equal(formatFact(fact("value", null, 1234.5), "number"), "Value: 1,234.5");
  assert.equal(
    formatFact(fact("sum_amount_total", null, 8420000), null),
    "Total: 8,420,000",
  );
});

test("a name ending in _pct is a percentage in points", () => {
  assert.equal(
    formatFact(fact("sum_amount_top_share_pct", null, 46.2), "currency"),
    "Top share: 46.2%",
  );
});

test("change_pct carries its sign", () => {
  assert.equal(
    formatFact(fact("sum_amount_change_pct", null, 153), "currency"),
    "Change: +153%",
  );
  assert.equal(
    formatFact(fact("sum_amount_change_pct", null, -4.1), "currency"),
    "Change: -4.1%",
  );
  assert.equal(
    formatFact(fact("count_change_pct", null, 0), null),
    "Change: 0%",
  );
});

test("counts and point totals are plain integers", () => {
  assert.equal(formatFact(fact("row_count", null, 8860), "currency"), "Rows: 8,860");
  assert.equal(
    formatFact(fact("sum_amount_points", null, 24), "currency"),
    "Points: 24",
  );
});

test("a labelled fact puts the point label between name and number", () => {
  assert.equal(
    formatFact(fact("sum_amount_highest", "Nov 2026", 2708725.63), "currency"),
    "Highest: Nov 2026 — $2,708,725.63",
  );
});

test("an unlabelled fact is just name and number", () => {
  assert.equal(
    formatFact(fact("sum_amount_total", null, 40666508.72), "currency"),
    "Total: $40,666,508.72",
  );
});

test("known fact names read as words, including trend kinds", () => {
  assert.equal(
    formatFact(fact("biggest_increase", "Sep 2026", 612345.5), "currency"),
    "Biggest increase: Sep 2026 — $612,345.50",
  );
  assert.equal(
    formatFact(fact("sum_amount_biggest_decrease", "Feb 2026", -55000), "currency"),
    "Biggest decrease: Feb 2026 — -$55,000.00",
  );
  assert.equal(formatFact(fact("sum_amount_first", "Jan 2026", 1000), "number"), "First: Jan 2026 — 1,000");
  assert.equal(formatFact(fact("sum_amount_last", "Dec 2026", 999), "number"), "Last: Dec 2026 — 999");
  assert.equal(formatFact(fact("sum_amount_lowest", "May 2026", 12.5), "number"), "Lowest: May 2026 — 12.5");
});

test("unknown fact names become sentence case", () => {
  assert.equal(
    formatFact(fact("sum_amount_mode", null, 3), "number"),
    "Sum amount mode: 3",
  );
  assert.equal(
    formatFact(fact("avg_daily_revenue", null, 12345.678), "currency"),
    "Avg daily revenue: $12,345.68",
  );
});

test("the built-in mirror matches the library's exact style", async () => {
  const ui = await import("@visual-ui/components");
  for (const style of ["number", "currency", "percent"] as const) {
    for (const value of [0, 1234.5, 40666508.72, -4.1, 8860, 0.256]) {
      assert.equal(
        fallbackFormatValue(value, style),
        ui.formatValue(value, style, undefined, "exact"),
        `mirror and library agree on ${style} ${value}`,
      );
    }
  }
});
