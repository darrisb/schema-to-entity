/**
 * CN-004 / CV-002: DOM builders for the relationships screen.
 *
 * renderRelationships lays the four review sections into a container, one
 * ui-card per relationship. Each card carries a status ui-badge in the
 * review colour of its bucket (proposed warning, confirmed success,
 * declared neutral, rejected danger) and a neutral outline badge for the
 * origin, so the state reads at a glance instead of as prose. The view
 * calls no API and decides nothing: every button hands its relationship id
 * to the RelationshipHandlers the screen passes in. All text reaches the
 * DOM as textContent or attributes, never as parsed HTML, so values from
 * the API cannot inject markup.
 */

import type {
  GraphRelationship,
  RelationshipStatus,
  SchemaGraph,
} from "../api/types.js";
import { evidenceText, summary } from "./model.js";
import type { RelationshipGroups } from "./model.js";

/** The ui-badge tones, spelled as the component expects them. */
type BadgeTone = "neutral" | "success" | "warning" | "danger" | "info";

/** One relationship card's status pill: label plus review-meaning tone. */
const STATUS_BADGES: Record<RelationshipStatus, { label: string; tone: BadgeTone }> = {
  proposed: { label: "Proposed", tone: "warning" },
  confirmed: { label: "Confirmed", tone: "success" },
  declared: { label: "Declared", tone: "neutral" },
  rejected: { label: "Rejected", tone: "danger" },
};

/** One callback per action a card offers, each given the relationship id. */
export interface RelationshipHandlers {
  onConfirm(id: string): void;
  onReject(id: string): void;
  onUndo(id: string): void;
  onRemove(id: string): void;
}

interface SectionSpec {
  /** The bucket of the groups this section renders. */
  key: keyof RelationshipGroups;
  /** Section heading, prefixed with the live count. */
  title: string;
  /** Message the empty section shows instead of nothing. */
  emptyMessage: string;
}

/** Screen order: what to review first, then the settled buckets. */
const SECTIONS: readonly SectionSpec[] = [
  { key: "proposed", title: "Proposed", emptyMessage: "Nothing is waiting for review." },
  { key: "confirmed", title: "Confirmed", emptyMessage: "No proposals have been confirmed yet." },
  { key: "declared", title: "Declared", emptyMessage: "No source declares foreign keys." },
  { key: "rejected", title: "Rejected", emptyMessage: "Nothing has been rejected." },
];

/** Replaces the container's children with the four review sections. */
export function renderRelationships(
  container: HTMLElement,
  groups: RelationshipGroups,
  graph: SchemaGraph,
  handlers: RelationshipHandlers,
): void {
  const sections = SECTIONS.map((section) => {
    const items = groups[section.key];
    const element = document.createElement("section");
    element.className = "relationships-section";
    element.setAttribute("data-section", section.key);

    const heading = document.createElement("h2");
    heading.className = "section-heading";
    heading.textContent = `${section.title} (${String(items.length)})`;
    element.appendChild(heading);

    if (items.length === 0) {
      element.appendChild(textRow(section.emptyMessage));
      return element;
    }
    for (const relationship of items) {
      element.appendChild(buildCard(relationship, graph, handlers));
    }
    return element;
  });
  container.replaceChildren(...sections);
}

/**
 * Disables or re-enables every ui-button inside the card for one
 * relationship id and returns the affected buttons. No-op when that card is
 * not under root — a reload may already have replaced it. The returned nodes
 * let a caller re-toggle exactly the card the user clicked after an await,
 * without re-querying by id: a re-render may meanwhile have put a different,
 * live card under the same id.
 */
export function setRelationshipButtonsEnabled(
  root: HTMLElement,
  id: string,
  enabled: boolean,
): HTMLElement[] {
  const buttons: HTMLElement[] = [];
  for (const card of root.querySelectorAll("ui-card")) {
    if (card.getAttribute("data-relationship-id") !== id) {
      continue;
    }
    buttons.push(...Array.from(card.querySelectorAll<HTMLElement>("ui-button")));
  }
  setButtonsEnabled(buttons, enabled);
  return buttons;
}

/** Sets or clears disabled on exactly these button nodes, wherever they sit. */
export function setButtonsEnabled(buttons: readonly HTMLElement[], enabled: boolean): void {
  for (const button of buttons) {
    if (enabled) {
      button.removeAttribute("disabled");
    } else {
      button.setAttribute("disabled", "");
    }
  }
}

/** One relationship as a card: summary title, status/origin badges, evidence, actions. */
function buildCard(
  relationship: GraphRelationship,
  graph: SchemaGraph,
  handlers: RelationshipHandlers,
): HTMLElement {
  const card = document.createElement("ui-card");
  card.setAttribute("data-relationship-id", relationship.id);
  card.setAttribute("title", summary(relationship, graph));

  const meta = document.createElement("div");
  meta.className = "relationship-meta";
  const status = STATUS_BADGES[relationship.status];
  meta.replaceChildren(
    badge("status", status.label, status.tone),
    badge("origin", capitalize(relationship.origin), "neutral", "outline"),
  );
  card.appendChild(meta);

  if (relationship.confidence !== null) {
    const percent = String(Math.round(relationship.confidence * 100));
    card.appendChild(textRow(`Confidence: ${percent}%`));
  }
  const evidence = evidenceText(relationship);
  if (evidence !== "") {
    // Declared foreign keys need no evidence; an empty line would read like a gap.
    card.appendChild(textRow(`Evidence: ${evidence}`));
  }

  const buttons = buttonsFor(relationship, handlers);
  if (buttons.length > 0) {
    const actions = document.createElement("div");
    actions.className = "relationship-actions";
    actions.replaceChildren(...buttons);
    card.appendChild(actions);
  }
  return card;
}

/**
 * The actions one relationship offers: proposals get Confirm and Reject,
 * decisions already stored get Undo (clears the decision), declared keys are
 * the databases' own and get nothing, and manual relationships additionally
 * get Remove, which deletes the asserted link.
 */
function buttonsFor(
  relationship: GraphRelationship,
  handlers: RelationshipHandlers,
): HTMLElement[] {
  const { id, status, origin } = relationship;
  const buttons: HTMLElement[] = [];
  if (status === "proposed") {
    buttons.push(actionButton("Confirm", "confirm", "primary", () => handlers.onConfirm(id)));
    buttons.push(actionButton("Reject", "reject", "secondary", () => handlers.onReject(id)));
  }
  if (status === "confirmed" || status === "rejected") {
    buttons.push(actionButton("Undo", "undo", "secondary", () => handlers.onUndo(id)));
  }
  if (origin === "manual") {
    buttons.push(actionButton("Remove", "remove", "ghost", () => handlers.onRemove(id)));
  }
  return buttons;
}

function actionButton(
  label: string,
  action: string,
  variant: string,
  onClick: () => void,
): HTMLElement {
  const button = document.createElement("ui-button");
  button.setAttribute("label", label);
  button.setAttribute("data-action", action);
  button.setAttribute("variant", variant);
  button.addEventListener("click", () => {
    // setRelationshipButtonsEnabled marks buttons whose decision is in
    // flight, but ui-button's disabled only blocks its inner button: a click
    // that reaches the host still fires this listener, so ignore it here.
    if (button.hasAttribute("disabled")) {
      return;
    }
    onClick();
  });
  return button;
}

function textRow(content: string): HTMLElement {
  const text = document.createElement("ui-text");
  text.setAttribute("content", content);
  return text;
}

/** A ui-badge pill; the omitted variant falls back to the component's soft. */
function badge(name: string, label: string, tone: BadgeTone, variant?: string): HTMLElement {
  const element = document.createElement("ui-badge");
  element.setAttribute("data-badge", name);
  element.setAttribute("label", label);
  element.setAttribute("tone", tone);
  if (variant !== undefined) {
    element.setAttribute("variant", variant);
  }
  return element;
}

/** Wire values arrive lower-cased; badges read better capitalised. */
function capitalize(value: string): string {
  return value.charAt(0).toUpperCase() + value.slice(1);
}
