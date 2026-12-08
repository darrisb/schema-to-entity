/**
 * CV-004: the checked facts under a widget as one readable line each.
 *
 * formatFact turns one WidgetFacts.Fact into "Highest: Nov 2026 —
 * $2,708,725.63": a reader-facing name, the fact's optional point label
 * and the number formatted by what it means. A name ending in _pct is a
 * percentage printed in points ("46.2%"), and change_pct carries its
 * sign ("+153%", "-4.1%"); row counts and point counts are plain
 * integers; everything else follows the widget's own format through the
 * library's formatValue with style exact (currency -> "$40,666,508.72",
 * number -> "1,234.5"). Known fact names read as words (FACT_LABELS
 * below, matched exactly or on a trailing segment, since WidgetFacts
 * names a chart fact after its measure: sum_amount_total ends in
 * _total); an unknown name becomes sentence case.
 *
 * The library module must not evaluate at import time here: its
 * component classes extend HTMLElement when the module runs, before a
 * test's installDom() (the same constraint and the same pattern as
 * feedback.ts). Screens therefore call loadValueFormatter() before
 * drawing summaries, and formatFact until the library is in works
 * through fallbackFormatValue — a fixed mirror of formatValue's exact
 * style — so an unprimed formatter can never throw mid-render or print
 * a differently shaped number.
 */

import type { ChartValueFormat } from "@visual-ui/components";
import type { DashboardWidgetFormat, WidgetFact } from "../api/types.js";

/** The library's formatValue, as this module calls it. */
type FormatValue = (
  value: number,
  format: ChartValueFormat,
  currency?: string,
  style?: "exact" | "compact",
) => string;

/** The loaded library formatter; null until loadValueFormatter() resolves. */
let libraryFormatValue: FormatValue | null = null;

/**
 * Loads the library's formatValue for formatFact. Never rejects: without a
 * DOM (or if the import otherwise fails) formatFact keeps using its own
 * exact-style mirror. In the browser the dynamic import resolves from the
 * module cache main.ts already filled.
 */
export async function loadValueFormatter(): Promise<void> {
  if (libraryFormatValue !== null) {
    return;
  }
  try {
    const ui = await import("@visual-ui/components");
    libraryFormatValue = ui.formatValue;
  } catch {
    // No DOM yet: formatFact falls back to fallbackFormatValue.
  }
}

/** formatValue's exact style per format, fixed so fallback output matches. */
const FALLBACK_STYLES: Record<ChartValueFormat, Intl.NumberFormat> = {
  number: new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 }),
  currency: new Intl.NumberFormat("en-US", {
    style: "currency",
    currency: "USD",
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }),
  percent: new Intl.NumberFormat("en-US", {
    style: "percent",
    maximumFractionDigits: 1,
  }),
};

/**
 * formatValue's exact style, mirrored for calls made before the library is
 * loaded. Exported for the equivalence test; screens reach the library
 * through loadValueFormatter().
 */
export function fallbackFormatValue(
  value: number,
  format: ChartValueFormat,
): string {
  return FALLBACK_STYLES[format].format(value);
}

/** A widget-formatted number: the library once loaded, the mirror before. */
function widgetValueText(
  value: number,
  widgetFormat: DashboardWidgetFormat | null,
): string {
  const format: ChartValueFormat = widgetFormat ?? "number";
  return libraryFormatValue !== null
    ? libraryFormatValue(value, format, undefined, "exact")
    : fallbackFormatValue(value, format);
}

/** Up to one decimal: WidgetFacts rounds every percentage to one already. */
const PERCENT_POINTS = new Intl.NumberFormat("en-US", {
  maximumFractionDigits: 1,
});

/** Plain integers: row counts and point counts. */
const PLAIN_INTEGER = new Intl.NumberFormat("en-US", {
  maximumFractionDigits: 0,
});

/** An _pct value is percentage points, not a ratio: 46.2 -> "46.2%". */
function percentValueText(value: number, signed: boolean): string {
  const magnitude = PERCENT_POINTS.format(Math.abs(value));
  if (value > 0) {
    return `${signed ? "+" : ""}${magnitude}%`;
  }
  return value < 0 ? `-${magnitude}%` : "0%";
}

/**
 * The reader-facing name of a fact: WidgetFacts names facts after their
 * measure, so an exact known name or a known trailing segment labels it;
 * anything else becomes sentence case ("Sum amount mode").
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

/** True for change_pct and a measure's change_pct (sum_amount_change_pct). */
function isChangePercent(name: string): boolean {
  return name === "change_pct" || name.endsWith("_change_pct");
}

/** True for a bare count/points fact: row_count, sum_amount_points. */
function isCount(name: string): boolean {
  return /(?:^|_)(count|points)$/.test(name);
}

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
  const words = name.replace(/_/g, " ").toLowerCase().trim();
  return words === "" ? words : words.charAt(0).toUpperCase() + words.slice(1);
}

/** One fact's number, formatted by what the name says it is. */
function factValueText(
  name: string,
  value: number,
  widgetFormat: DashboardWidgetFormat | null,
): string {
  if (isChangePercent(name)) {
    return percentValueText(value, true);
  }
  if (name.endsWith("_pct")) {
    return percentValueText(value, false);
  }
  if (isCount(name)) {
    return PLAIN_INTEGER.format(value);
  }
  return widgetValueText(value, widgetFormat);
}

/**
 * One readable fact line: "Highest: Nov 2026 — $2,708,725.63" when the fact
 * carries a point label, "Total: $40,666,508.72" when it does not.
 */
export function formatFact(
  fact: WidgetFact,
  widgetFormat: DashboardWidgetFormat | null,
): string {
  const label = factLabel(fact.name);
  const value = factValueText(fact.name, fact.value, widgetFormat);
  return fact.label === null
    ? `${label}: ${value}`
    : `${label}: ${fact.label} — ${value}`;
}
