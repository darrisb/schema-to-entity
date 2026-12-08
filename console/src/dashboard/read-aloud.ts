/**
 * CV-008: reading a generated dashboard aloud.
 *
 * The Ask screen offers a 'Read aloud' button beside the dashboard title that
 * speaks the dashboard with the browser's own speech synthesis (no audio, no
 * server): buildSpeech turns the spec plus the summaries currently shown on
 * screen into one plain text — the title, then each widget's summary in spec
 * order, skipping widgets without one — and the numbers stay exactly as the
 * summaries wrote them (they were already checked against the real query
 * results, and the summaries are only ever shown as text anyway).
 *
 * createReadAloudButton builds the ghost ui-button on an injected synthesis
 * (the screen defaults to window.speechSynthesis, tests hand in a fake):
 * while the synthesis is speaking the button reads 'Stop' and pressing it
 * cancels; otherwise the next press speaks the current text, so the button
 * follows the summaries as they arrive. When a reading finishes on its own —
 * or the utterance errors — the utterance's end handler brings the label back
 * to 'Read aloud', so the button is never stuck offering to stop a silence.
 * The button starts hidden — the screen shows it once a summary exists — and
 * null comes back when the runtime has no speech synthesis at all (happy-dom
 * included), so the screen can skip it.
 */

import type { DashboardSpec } from "../api/types.js";

/**
 * The utterance properties this module touches: the text to speak, and the
 * completion hooks a real SpeechSynthesisUtterance also carries, which the
 * button uses to restore its idle label when the reading ends or fails.
 */
export interface SpeechUtterance {
  text: string;
  onend?: (() => void) | null;
  onerror?: (() => void) | null;
}

/**
 * The subset of the browser's SpeechSynthesis this screen uses; the real
 * window.speechSynthesis satisfies it, tests can hand in a stand-in.
 */
export interface SpeechSynthesisLike {
  readonly speaking: boolean;
  readonly pending: boolean;
  speak(utterance: SpeechUtterance): void;
  cancel(): void;
}

/** The window shape this module reads; anything else is left untouched. */
type SpeechWindow = {
  speechSynthesis?: SpeechSynthesisLike;
  SpeechSynthesisUtterance?: new (text: string) => SpeechUtterance;
};

/**
 * This runtime's speech synthesis, or null when the browser (or happy-dom)
 * offers none — the screen shows no read-aloud button in that case.
 */
export function speechSynthesis(): SpeechSynthesisLike | null {
  const scope = window as unknown as SpeechWindow;
  return scope.speechSynthesis ?? null;
}

/**
 * An utterance carrying the text: a real SpeechSynthesisUtterance when the
 * runtime declares the constructor, a plain stand-in otherwise (an injected
 * synthesis only ever reads the text back).
 */
function utteranceFor(text: string): SpeechUtterance {
  const scope = window as unknown as SpeechWindow;
  const Utterance = scope.SpeechSynthesisUtterance;
  return Utterance === undefined ? { text } : new Utterance(text);
}

/** True while the synthesis is busy, so the button can offer to stop it. */
function isReading(synthesis: SpeechSynthesisLike): boolean {
  return synthesis.speaking || synthesis.pending;
}

/** The button labels: idle, and while a reading runs. */
const READ_LABEL = "Read aloud";
const STOP_LABEL = "Stop";

/**
 * The text to speak for a dashboard: the title as the opening sentence, then
 * every widget's summary text in spec order — widgets the summaries map has
 * no text for are skipped, and numbers are kept exactly as written. A spec
 * without a title and without summaries reads as nothing at all.
 */
export function buildSpeech(
  spec: DashboardSpec,
  summaries: Record<string, string>,
): string {
  const parts: string[] = [];
  const title = spec.title.trim();
  if (title !== "") {
    parts.push(`${title}.`);
  }
  for (const widget of spec.widgets) {
    const summary = summaries[widget.id];
    if (summary === undefined) {
      continue;
    }
    const text = summary.trim();
    if (text !== "") {
      parts.push(text);
    }
  }
  return parts.join(" ");
}

/** The read-aloud control: its button, and the way to cancel a running reading. */
export interface ReadAloudButton {
  button: HTMLElement;
  /** Cancels whatever is being spoken and resets the label. */
  stop(): void;
}

/**
 * The 'Read aloud' ghost ui-button on this synthesis (resolved when the
 * button is built, so the screen can pass null and tests can pass a fake):
 * hidden until the screen has a summary to read, it speaks the current
 * getText() on a press and reads 'Stop' while the synthesis is busy —
 * pressing it then cancels. A press with nothing to say does nothing. When a
 * reading finishes or its utterance errors, the label goes back to idle.
 * Returns null when no synthesis is available, so the screen can skip the
 * button.
 */
export function createReadAloudButton(
  getText: () => string,
  synthesis: SpeechSynthesisLike | null = speechSynthesis(),
): ReadAloudButton | null {
  if (synthesis === null) {
    return null;
  }
  const engine: SpeechSynthesisLike = synthesis;

  const button = document.createElement("ui-button");
  button.setAttribute("label", READ_LABEL);
  button.setAttribute("variant", "ghost");
  button.setAttribute("data-action", "read-aloud");
  button.hidden = true;

  // The utterance being read aloud: its end/error handler only owns the
  // button while it is the active one, so a late event from a cancelled
  // reading cannot reset the label in the middle of a newer one.
  let active: SpeechUtterance | null = null;

  /** The end/error handler for the utterance handed to the synthesis. */
  function whenFinished(utterance: SpeechUtterance): () => void {
    return () => {
      if (active !== utterance) {
        return;
      }
      active = null;
      button.setAttribute("label", READ_LABEL);
    };
  }

  button.addEventListener("click", () => {
    if (isReading(engine)) {
      active = null;
      engine.cancel();
      button.setAttribute("label", READ_LABEL);
      return;
    }
    const text = getText();
    if (text === "") {
      return;
    }
    const utterance = utteranceFor(text);
    utterance.onend = whenFinished(utterance);
    utterance.onerror = whenFinished(utterance);
    active = utterance;
    engine.speak(utterance);
    button.setAttribute("label", STOP_LABEL);
  });

  function stop(): void {
    active = null;
    if (isReading(engine)) {
      engine.cancel();
    }
    button.setAttribute("label", READ_LABEL);
  }

  return { button, stop };
}
