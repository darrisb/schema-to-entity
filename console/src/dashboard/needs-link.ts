import type { MissingLink, MissingLinkCandidate } from "../api/types.js";

/** Removes the source prefix from a graph column id for a readable suggestion. */
function readableColumn(id: string): string {
  const colon = id.indexOf(":");
  return colon >= 0 ? id.slice(colon + 1) : id;
}

/** Heading shown for one missing relationship. */
export function missingLinkHeading(link: MissingLink): string {
  return `I need to know how ${link.label || readableColumn(link.column)} connects to another table to answer this.`;
}

/** One candidate's readable suggestion line. */
export function suggestedLinkText(link: MissingLink, candidate: MissingLinkCandidate): string {
  const confidence =
    candidate.confidence === null
      ? ""
      : `, ${Math.round(candidate.confidence * 100)}% match`;
  return `Suggested link: ${readableColumn(link.column)} → ${readableColumn(candidate.to)} (${candidate.status}${confidence})`;
}

/** The fallback text when graph analysis found no candidate relationship. */
export function noSuggestedLinkText(): string {
  return "No link was suggested.";
}
