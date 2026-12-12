import test from "node:test";
import assert from "node:assert/strict";
import type { MissingLink } from "../../api/types.js";
import {
  missingLinkHeading,
  noSuggestedLinkText,
  suggestedLinkText,
} from "../needs-link.js";

const link: MissingLink = {
  column: "sales:invoices.customer_id",
  label: "invoices.customer_id",
  candidates: [],
};

test("needs-link text names the table and proposed relationship", () => {
  assert.equal(
    missingLinkHeading(link),
    "I need to know how invoices.customer_id connects to another table to answer this.",
  );
  assert.equal(
    suggestedLinkText(link, {
      id: "sales:invoices.customer_id->sales:customers.id",
      to: "sales:customers.id",
      status: "proposed",
      confidence: 0.92,
    }),
    "Suggested link: invoices.customer_id → customers.id (proposed, 92% match)",
  );
});

test("needs-link text has a no-suggestion fallback", () => {
  assert.equal(noSuggestedLinkText(), "No link was suggested.");
});
