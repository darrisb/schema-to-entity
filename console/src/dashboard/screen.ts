/**
 * DB-008: controller for the Ask screen — a question in, a dashboard out.
 *
 * The user types (or speaks) a question and presses Generate; the screen
 * calls generateDashboard and the API answers with a validated spec or a
 * list of validation errors. The LLM never returns numbers: on success the
 * screen renders the spec's title and a responsive grid of widget cards
 * (render.ts), then loads every widget's own query in parallel through the
 * normal read-only data API — set data-ds-status loading, GET widgetUrl,
 * write data-bound-rows as the JSON of widgetRows and flip the status to
 * ready or empty. A widget that fails keeps its failure to itself
 * (data-ds-status=error, data-ds-error), exactly like the data screen's
 * table; only generation failures use the screen banner above the grid.
 *
 * SM-004: once the widgets have their data, the screen asks
 * summarizeDashboard once for the whole dashboard — marking every card
 * 'Writing summaries…' while that call runs — and shows each widget's
 * checked summary under it (showSummary in render.ts). A 404 (summaries off,
 * which the client resolves to null) leaves no trace; a failed call is a
 * small muted note per card and never hides a chart.
 *
 * The last five successful questions are remembered in memory only (no
 * storage) and offered back as quick-pick buttons under the input; clicking
 * one refills the input and generates again. The microphone button comes
 * from speech.ts and is hidden when the runtime has no speech recognition.
 *
 * FU-001: while a dashboard is on screen the Generate button reads 'Update
 * dashboard' and every question is sent with the current spec as previous,
 * so the API answers with the complete updated spec (follow-up generation);
 * the new 'New dashboard' button clears the current spec and the results,
 * making the next question start a fresh dashboard again. Clearing also
 * retires the dashboard an in-flight answer belongs to: when that answer
 * arrives it is dropped rather than redrawing the cleared screen.
 *
 * RF-006: a generate that cannot deliver a dashboard leads with plain
 * language in the banner — a heading and an advice line, with the technical
 * detail (the validation errors of a 422, the server message of a 502) one
 * click away behind a 'Show details' button. Other errors keep the old
 * single-message banner. Every detail line is set with textContent.
 *
 * CV-003: before laying out a spec the screen fetches the schema graph once
 * for the whole dashboard (a failure only means untyped table columns), so
 * table widgets get typed columns without a fetch each; the grid places the
 * kpi row first, then the charts (two columns, tables span the full width —
 * see styles.css), keeping each group's spec order; and a loaded table
 * writes the page's data-bound-total so ui-table can show its row range.
 *
 * CV-004: the summary pass loads the library value formatter
 * (loadValueFormatter in facts.ts — resolved from the module cache in the
 * browser) before drawing any card, and hands each widget its own format:
 * the fallback fact list and the list behind the Facts toggle then read
 * "Total: $40,666,508.72", "Top share: 46.2%", "Change: +153%", with
 * counts as plain integers (formatFact in facts.ts).
 *
 * CV-006: when the spec carries an interpretation, a muted panel sits above
 * the widgets: 'I understood:' followed by the restated question, one small
 * neutral outline badge per plain-language filter plus the breakdown, and a
 * short muted 'Assuming:' list when the answer named assumptions. Every line
 * is textContent or a ui-badge label attribute, never innerHTML. The panel
 * stays hidden when the spec has no interpretation, and because the whole
 * dashboard (panel included) is rebuilt per answer, a follow-up replaces it
 * with the updated spec's interpretation.
 *
 * CV-007: a spoken question is shown, not fired. While listening the mic
 * button reads 'Listening…' and interim results stream into the question
 * box; clicking the mic again stops listening. When recognition ends, the
 * final transcript sits in the question box and a countdown starts: 'Generating
 * in 3…' counting down each second, with a Cancel ghost button. At zero the
 * question generates exactly like a button press (a follow-up while a
 * dashboard is on screen). Typing in or focusing the question box, or pressing
 * Cancel, stops the countdown and leaves the text for editing. The countdown
 * runs on injected timers (AskTimers, defaulting to setTimeout/clearTimeout)
 * so tests can drive its seconds.
 *
 * CV-008: a ghost 'Read aloud' button sits next to the dashboard title and
 * speaks the dashboard through the browser's speech synthesis — read-aloud.ts
 * builds the text (the title, then the summaries currently on screen in widget
 * order, numbers as written). The button only exists when the runtime has
 * speechSynthesis (injected via startAsk for tests, defaulting to the
 * window's) and stays hidden until the summary pass shows its first summary;
 * while a reading runs it reads 'Stop' and pressing it cancels. Starting a
 * new dashboard — generating or clearing — cancels whatever was being read.
 *
 * CV-009: clicking a bar or a line-chart point drills down. The vendored
 * interactive charts dispatch a bubbling point-click on the widget element,
 * so one delegated listener on the results area covers every chart: the click
 * turns into the question 'Break down <widget title> for <label>' (the detail
 * label, falling back to its raw category), which is placed in the question
 * box and generated exactly like an Update dashboard press — a follow-up on
 * the current spec, so the interpretation panel and the summaries refresh
 * with the answer. Clicks while a dashboard is still being built are ignored,
 * and so are events that do not come from a chart on screen or carry no
 * usable label.
 *
 * Like every screen, startAsk returns a pending() accessor that resolves
 * once all screen work started so far has finished.
 */

import { ApiError, type ApiClient } from "../api/client.js";
import { screenFeedback, type ScreenFeedback } from "../feedback.js";
import type {
  DashboardInterpretation,
  MissingLink,
  DashboardResult,
  DashboardSpec,
  DashboardSummaries,
  DashboardWidget,
  SchemaGraph,
} from "../api/types.js";
import { missingLinkHeading, noSuggestedLinkText, suggestedLinkText } from "./needs-link.js";
import { loadValueFormatter } from "./facts.js";
import {
  buildSpeech,
  createReadAloudButton,
  speechSynthesis,
  type SpeechSynthesisLike,
} from "./read-aloud.js";
import {
  clearSummary,
  createWidgetCard,
  showSummary,
  showSummaryFailure,
  showSummaryPending,
} from "./render.js";
import {
  widgetRows,
  widgetTotal,
  widgetUrl,
  type WidgetQueryResponse,
} from "./spec.js";
import { createMicButton } from "./speech.js";

/** ui-input keeps its current value on the element; the screen reads it there. */
interface ValueElement extends HTMLElement {
  value: string;
}

/**
 * CV-007: the timer functions the voice countdown runs on, injected so tests
 * can fake the seconds. Defaults to the plain setTimeout/clearTimeout pair.
 */
export interface AskTimers {
  set(callback: () => void, ms: number): unknown;
  clear(handle: unknown): void;
}

const defaultTimers: AskTimers = {
  set: (callback, ms) => setTimeout(callback, ms),
  clear: (handle) => clearTimeout(handle as ReturnType<typeof setTimeout>),
};

/** CV-007: seconds the spoken question waits on screen before it generates. */
const VOICE_COUNTDOWN_SECONDS = 3;

/**
 * CV-009: the detail the vendored interactive charts dispatch with their
 * point-click CustomEvent (label is the axis-formatted category, category the
 * raw value). The package does not export the type, so it is restated here;
 * only the two texts the drill question is built from are read.
 */
interface ChartPointClickDetail {
  category: string;
  label: string;
  field: string;
  value: number;
  index: number;
}

/** The point-click detail of an event; null unless it carries the two texts. */
function pointClickDetail(event: Event): ChartPointClickDetail | null {
  if (!(event instanceof CustomEvent)) {
    return null;
  }
  const detail: unknown = event.detail;
  if (
    typeof detail !== "object" ||
    detail === null ||
    typeof (detail as ChartPointClickDetail).label !== "string" ||
    typeof (detail as ChartPointClickDetail).category !== "string"
  ) {
    return null;
  }
  return detail as ChartPointClickDetail;
}

/**
 * The last five questions that produced a dashboard, newest first, kept in
 * module state so they survive navigating away and back (but not a reload —
 * that is what "in memory, not storage" means here).
 */
let recentQuestions: string[] = [];

/** The generic message when a widget query fails without a server message. */
function widgetErrorMessage(error: unknown): string {
  return error instanceof ApiError
    ? error.message
    : "Request failed — check that the API is reachable.";
}

/** RF-006: the plain-language banner texts for the two generate failures. */
const VALIDATION_HEADING = "Couldn't build a dashboard for that question";
const VALIDATION_ADVICE = "Try rephrasing it, or ask about fewer things at once.";
const MODEL_HEADING = "The AI model didn't respond";
const NO_SPEC_DETAIL = "No valid dashboard could be generated for that question.";

/**
 * CV-006: one small neutral outline ui-badge; the label attribute carries the
 * plain-language text, which the component renders as text, never as HTML.
 */
function interpretationBadge(kind: string, label: string): HTMLElement {
  const badge = document.createElement("ui-badge");
  badge.setAttribute("data-badge", kind);
  badge.setAttribute("label", label);
  badge.setAttribute("tone", "neutral");
  badge.setAttribute("variant", "outline");
  return badge;
}

/**
 * CV-006: the 'I understood' panel above the widgets — the restated question,
 * one neutral outline badge per filter and for the breakdown, and a muted
 * 'Assuming:' list of the assumptions. The texts are bounded plain display
 * text (the spec validator says so) and every one of them is set with
 * textContent or a label attribute; blank entries render nothing. The panel
 * is empty and hidden when the spec carries no interpretation (specs from
 * before it, or answers that omitted it) or shows nothing displayable.
 */
function createInterpretationPanel(
  interpretation: DashboardInterpretation | null,
): HTMLElement {
  const panel = document.createElement("div");
  panel.className = "dashboard-interpreted";
  panel.setAttribute("data-interpreted", "");
  if (interpretation === null) {
    panel.hidden = true;
    return panel;
  }

  const children: HTMLElement[] = [];
  const restated = interpretation.restated.trim();
  if (restated !== "") {
    const line = document.createElement("p");
    line.className = "interpreted-restated";
    const heading = document.createElement("span");
    heading.className = "interpreted-heading";
    heading.textContent = "I understood:";
    line.appendChild(heading);
    line.appendChild(document.createTextNode(` ${restated}`));
    children.push(line);
  }

  const badges = interpretation.filters
    .filter((filter) => filter.trim() !== "")
    .map((filter) => interpretationBadge("filter", filter));
  const breakdown = interpretation.breakdown;
  if (breakdown !== null && breakdown.trim() !== "") {
    badges.push(interpretationBadge("breakdown", breakdown));
  }
  if (badges.length > 0) {
    const row = document.createElement("div");
    row.className = "interpreted-badges";
    row.append(...badges);
    children.push(row);
  }

  const assumptions = interpretation.assumptions.filter(
    (assumption) => assumption.trim() !== "",
  );
  if (assumptions.length > 0) {
    const box = document.createElement("div");
    box.className = "interpreted-assumptions";
    const heading = document.createElement("p");
    heading.className = "interpreted-heading";
    heading.textContent = "Assuming:";
    const list = document.createElement("ul");
    for (const assumption of assumptions) {
      const item = document.createElement("li");
      item.textContent = assumption;
      list.appendChild(item);
    }
    box.append(heading, list);
    children.push(box);
  }

  panel.replaceChildren(...children);
  panel.hidden = children.length === 0;
  return panel;
}

/**
 * Builds the Ask screen inside container, generating through client.
 * CV-008: synthesis is the speech engine the read-aloud button speaks with,
 * defaulting to the window's (null when this runtime has none); tests inject
 * a fake. Returns a function resolving once all screen work started so far
 * (generates and widget loads) has finished.
 */
export function startAsk(
  container: HTMLElement,
  client: ApiClient,
  timers: AskTimers = defaultTimers,
  synthesis: SpeechSynthesisLike | null = speechSynthesis(),
  feedback: ScreenFeedback = screenFeedback,
): () => Promise<void> {
  const header = document.createElement("ui-card");
  header.setAttribute("title", "Ask");
  header.setAttribute(
    "description",
    "Ask a question about the data; the answer is a validated dashboard spec, and every widget runs its own read-only query.",
  );

  const ask = document.createElement("ui-card");
  ask.setAttribute("title", "Question");

  const questionInput = document.createElement("ui-input") as ValueElement;
  questionInput.setAttribute("label", "Ask a question");
  questionInput.setAttribute("placeholder", "For example: revenue by month…");
  questionInput.setAttribute("data-input", "question");

  const generateButton = document.createElement("ui-button");
  generateButton.setAttribute("label", "Generate");
  generateButton.setAttribute("data-action", "generate");
  generateButton.addEventListener("click", () => {
    void begin(generate);
  });

  /** Clears the current spec so the next question starts a fresh dashboard. */
  const newButton = document.createElement("ui-button");
  newButton.setAttribute("label", "New dashboard");
  newButton.setAttribute("variant", "secondary");
  newButton.setAttribute("data-action", "new-dashboard");
  newButton.hidden = true;
  newButton.addEventListener("click", () => {
    stopVoiceCountdown();
    clearDashboard();
    clearError();
    clearStatus();
  });

  const status = document.createElement("ui-text");
  status.setAttribute("data-info", "status");
  status.setAttribute("content", "");

  const quickPicks = document.createElement("div");
  quickPicks.className = "quick-questions";
  quickPicks.hidden = true;

  // CV-007: the question a spoken transcript starts is shown, not fired: the
  // countdown under the question box announces the coming generate and gives
  // the user the second to correct it.
  let countdownHandle: unknown = null;

  const cancelButton = document.createElement("ui-button");
  cancelButton.setAttribute("label", "Cancel");
  cancelButton.setAttribute("variant", "ghost");
  cancelButton.setAttribute("data-action", "cancel-generation");
  cancelButton.hidden = true;
  cancelButton.addEventListener("click", () => {
    stopVoiceCountdown();
  });

  /** Kills a running countdown, clears its note; the text stays for editing. */
  function stopVoiceCountdown(): void {
    if (countdownHandle === null) {
      return;
    }
    timers.clear(countdownHandle);
    countdownHandle = null;
    cancelButton.hidden = true;
    clearStatus();
  }

  /** Shows 'Generating in n…' once a second, then generates at zero. */
  function startVoiceCountdown(): void {
    stopVoiceCountdown();
    cancelButton.hidden = false;
    let remaining = VOICE_COUNTDOWN_SECONDS;
    const showStep = (): void => {
      showStatus(`Generating in ${remaining}…`);
      remaining -= 1;
      countdownHandle = timers.set(() => {
        if (remaining === 0) {
          stopVoiceCountdown();
          void begin(generate);
          return;
        }
        showStep();
      }, 1000);
    };
    showStep();
  }

  const micButton = createMicButton((transcript, isFinal) => {
    // Interim text lands in the box while speaking; the final transcript
    // starts the countdown, after which a generate is a follow-up just like
    // pressing the button.
    questionInput.value = transcript;
    if (isFinal) {
      startVoiceCountdown();
    }
  });

  const askRow = document.createElement("div");
  askRow.className = "ask-controls";
  askRow.appendChild(questionInput);
  askRow.appendChild(generateButton);
  askRow.appendChild(newButton);
  askRow.appendChild(micButton);
  askRow.appendChild(cancelButton);
  ask.appendChild(askRow);
  ask.appendChild(quickPicks);
  ask.appendChild(status);

  // Enter in the question box generates, like clicking the button.
  questionInput.addEventListener("submit", () => {
    void begin(generate);
  });

  // CV-007: touching the question box — typing in it or focusing it — stops
  // the voice countdown; the text stays so it can be corrected by hand.
  questionInput.addEventListener("input", () => {
    stopVoiceCountdown();
  });
  questionInput.addEventListener("focus", () => {
    stopVoiceCountdown();
  });

  const errorArea = document.createElement("div");
  errorArea.className = "screen-error";
  errorArea.setAttribute("role", "alert");
  errorArea.hidden = true;

  const results = document.createElement("div");
  results.className = "dashboard-results";

  container.replaceChildren(header, ask, errorArea, results);
  renderQuickPicks();

  /** The widgets currently on screen, in render order. */
  let dashboard: { widget: DashboardWidget; card: HTMLElement }[] = [];

  /**
   * The spec currently on screen. Sending it as the previous spec turns the
   * next question into a follow-up that updates this dashboard; it is null
   * whenever the results grid is empty (fresh screen, cleared or failed
   * generate, or the New dashboard button).
   */
  let currentSpec: DashboardSpec | null = null;

  /**
   * CV-009: true from the moment a generate runs until its dashboard is fully
   * on screen (the same window in which the button is disabled); chart clicks
   * that land inside it are ignored rather than queueing a second build.
   */
  let generating = false;

  /**
   * Counts the dashboards this screen has started over. Clearing the results
   * while a generate is in flight raises it, so the answer of a discarded
   * dashboard is dropped instead of repopulating the cleared screen.
   */
  let dashboardGeneration = 0;

  /** Screen work in flight (generates, widget loads); the queue drains to zero. */
  let inFlight = 0;
  /** Resolves when the in-flight queue drains; replaced whenever work starts. */
  let drained: Promise<void> = Promise.resolve();
  let markDrained: () => void = () => {};

  function begin(work: () => Promise<void>): void {
    inFlight += 1;
    if (inFlight === 1) {
      drained = new Promise<void>((resolve) => {
        markDrained = resolve;
      });
    }
    // generate and loadWidget both catch everything, so work() never rejects.
    void work().finally(() => {
      inFlight -= 1;
      if (inFlight === 0) {
        markDrained();
      }
    });
  }

  function showError(message: string): void {
    errorArea.textContent = message;
    errorArea.hidden = false;
  }

  function clearError(): void {
    errorArea.textContent = "";
    errorArea.hidden = true;
  }

  /**
   * RF-006: the plain-language banner: a heading, an optional advice line and
   * the technical detail lines hidden behind a 'Show details' ui-button
   * until it is clicked. Every line goes through textContent — server and
   * LLM text is never placed with innerHTML.
   */
  function showFriendlyError(
    heading: string,
    advice: string | null,
    details: readonly string[],
  ): void {
    const title = document.createElement("h3");
    title.className = "error-heading";
    title.textContent = heading;
    const children: HTMLElement[] = [title];
    if (advice !== null) {
      const line = document.createElement("p");
      line.className = "error-advice";
      line.textContent = advice;
      children.push(line);
    }
    if (details.length > 0) {
      const list = document.createElement("ul");
      list.className = "error-details";
      for (const detail of details) {
        const item = document.createElement("li");
        item.textContent = detail;
        list.appendChild(item);
      }
      list.hidden = true;
      const button = document.createElement("ui-button");
      button.setAttribute("label", "Show details");
      button.setAttribute("variant", "ghost");
      button.setAttribute("data-action", "show-details");
      button.addEventListener("click", () => {
        list.hidden = !list.hidden;
      });
      children.push(button, list);
    }
    errorArea.replaceChildren(...children);
    errorArea.hidden = false;
  }

  /** A question no valid spec could answer: heading first, errors one click away. */
  function showValidationFailure(
    errors: readonly string[],
    reason: string | null = null,
  ): void {
    showFriendlyError(
      reason ?? VALIDATION_HEADING,
      VALIDATION_ADVICE,
      errors.length > 0 ? errors : [NO_SPEC_DETAIL],
    );
  }

  /** Shows the confirmation path for a 422 that names a missing relationship. */
  function showNeedsLinkFailure(
    missingLinks: readonly MissingLink[],
    question: string,
    previous: DashboardSpec | null,
  ): void {
    const card = document.createElement("ui-card");
    card.setAttribute("title", "A link is needed");
    card.setAttribute("data-needs-link", "");

    const buttons: HTMLElement[] = [];
    for (const link of missingLinks) {
      const heading = document.createElement("p");
      heading.className = "needs-link-heading";
      heading.textContent = missingLinkHeading(link);
      card.appendChild(heading);

      if (link.candidates.length === 0) {
        const empty = document.createElement("p");
        empty.className = "needs-link-empty";
        empty.textContent = noSuggestedLinkText();
        card.appendChild(empty);
        continue;
      }

      for (const candidate of link.candidates) {
        const row = document.createElement("div");
        row.className = "needs-link-candidate";
        const suggestion = document.createElement("p");
        suggestion.textContent = suggestedLinkText(link, candidate);
        const confirm = document.createElement("ui-button");
        confirm.setAttribute("label", "Confirm link and retry");
        confirm.setAttribute("data-action", "confirm-link");
        confirm.addEventListener("click", () => {
          setNeedsLinkButtonsEnabled(buttons, false);
          begin(() => confirmAndRetry(candidate.id, question, previous, buttons));
        });
        row.append(suggestion, confirm);
        card.appendChild(row);
        buttons.push(confirm);
      }
    }

    const open = document.createElement("ui-button");
    open.setAttribute(
      "label",
      missingLinks.some((link) => link.candidates.length > 0)
        ? "Pick a different link"
        : "Open Relationships",
    );
    open.setAttribute("variant", "secondary");
    open.setAttribute("data-action", "open-relationships");
    open.addEventListener("click", () => {
      window.location.hash = "#/relationships";
    });
    card.appendChild(open);
    buttons.push(open);
    errorArea.replaceChildren(card);
    errorArea.hidden = false;
  }

  function setNeedsLinkButtonsEnabled(buttons: readonly HTMLElement[], enabled: boolean): void {
    for (const button of buttons) {
      if (enabled) {
        button.removeAttribute("disabled");
      } else {
        button.setAttribute("disabled", "");
      }
    }
  }

  async function confirmAndRetry(
    relationshipId: string,
    question: string,
    previous: DashboardSpec | null,
    buttons: readonly HTMLElement[],
  ): Promise<void> {
    try {
      await client.decideRelationship(relationshipId, "confirmed");
      feedback.notify("Link confirmed. Retrying your question.");
      questionInput.value = question;
      await generate(question, previous);
    } catch (error) {
      feedback.notify(
        error instanceof ApiError ? error.message : "Could not confirm the link.",
        "danger",
      );
      setNeedsLinkButtonsEnabled(buttons, true);
    }
  }

  /** The LLM call itself failed: heading first, the server message in details. */
  function showModelFailure(message: string): void {
    showFriendlyError(MODEL_HEADING, null, [message]);
  }

  function showStatus(message: string): void {
    status.setAttribute("content", message);
  }

  function clearStatus(): void {
    status.setAttribute("content", "");
  }

  /**
   * CV-008: stops a reading of the dashboard currently on screen; null when
   * no button is on screen or nothing was pressed. Raising it to a new
   * dashboard's button replaces it, clearing calls it.
   */
  let stopReading: (() => void) | null = null;

  /** Cancels the reading of the dashboard being replaced or cleared. */
  function cancelReading(): void {
    if (stopReading === null) {
      return;
    }
    const stop = stopReading;
    stopReading = null;
    stop();
  }

  /**
   * Clears the results area down to an empty grid and forgets the spec, raising
   * the generation so an answer still in flight belongs to no dashboard.
   */
  function clearDashboard(): void {
    cancelReading();
    dashboardGeneration += 1;
    dashboard = [];
    currentSpec = null;
    updateControls();
    results.replaceChildren(gridElement([]));
  }

  /**
   * Keeps the controls in step with the dashboard: while a spec is on
   * screen Generate reads 'Update dashboard' (the question becomes a
   * follow-up) and New dashboard is offered; otherwise it reads 'Generate'
   * and New dashboard hides.
   */
  function updateControls(): void {
    generateButton.setAttribute(
      "label",
      currentSpec === null ? "Generate" : "Update dashboard",
    );
    newButton.hidden = currentSpec === null;
  }

  /** Rebuilds the quick-pick row from the remembered questions. */
  function renderQuickPicks(): void {
    quickPicks.replaceChildren(
      ...recentQuestions.map((question) => {
        const pick = document.createElement("ui-button");
        pick.setAttribute("label", question);
        pick.setAttribute("variant", "secondary");
        pick.setAttribute("data-action", "quick-question");
        pick.addEventListener("click", () => {
          questionInput.value = question;
          void begin(generate);
        });
        return pick;
      }),
    );
    quickPicks.hidden = recentQuestions.length === 0;
  }

  /** Adds a successful question to the recents, newest first, at most five. */
  function rememberQuestion(question: string): void {
    recentQuestions = [
      question,
      ...recentQuestions.filter((entry) => entry !== question),
    ].slice(0, 5);
    renderQuickPicks();
  }

  /**
   * CV-009: drills into one chart click. The clicked chart's data-widget id
   * names the widget on screen; its title and the event's label (falling back
   * to the raw category when the chart had no formatted one) build the
   * question 'Break down <widget title> for <label>'. It goes into the box and
   * generates through the same path as the Update dashboard button, so it is
   * sent as a follow-up on the current spec and the interpretation and the
   * summaries refresh with the answer. Ignored: clicks while a dashboard is
   * being built, events from anything that is not a chart on screen, and
   * details without a usable label.
   */
  function drillInto(event: Event): void {
    if (generating) {
      return;
    }
    // point-click is dispatched on the chart host element, which reaches the
    // listener as the event target.
    const target = event.target;
    if (!(target instanceof HTMLElement)) {
      return;
    }
    const chart = target.closest<HTMLElement>("[data-widget]");
    if (chart === null) {
      return;
    }
    const id = chart.getAttribute("data-widget");
    const widget = dashboard.find((entry) => entry.widget.id === id)?.widget;
    if (widget === undefined) {
      return;
    }
    const detail = pointClickDetail(event);
    if (detail === null) {
      return;
    }
    const label =
      detail.label.trim() !== "" ? detail.label.trim() : detail.category.trim();
    if (label === "") {
      return;
    }
    questionInput.value = `Break down ${widget.title} for ${label}`;
    void begin(generate);
  }

  // One delegated listener covers every chart: point-click bubbles from the
  // widget element the components dispatch it on, and the grid is rebuilt per
  // answer, so the listener outlives the charts without ever duplicating.
  results.addEventListener("point-click", (event) => {
    drillInto(event);
  });

  /** The responsive grid: kpi row first, then charts, then full-width tables. */
  function gridElement(cards: HTMLElement[]): HTMLElement {
    const grid = document.createElement("div");
    grid.className = "dashboard-grid";
    const kpiRow = document.createElement("div");
    kpiRow.className = "dashboard-row";
    const charts: HTMLElement[] = [];
    const tables: HTMLElement[] = [];
    for (const card of cards) {
      const type = card.getAttribute("data-widget-type");
      if (type === "kpi") {
        kpiRow.appendChild(card);
      } else if (type === "table") {
        tables.push(card);
      } else {
        charts.push(card);
      }
    }
    if (kpiRow.childNodes.length > 0) {
      grid.appendChild(kpiRow);
    }
    grid.append(...charts, ...tables);
    return grid;
  }

  /**
   * The schema graph for table column typing, fetched once per dashboard. A
   * failure is not worth a banner: the widgets simply render untyped.
   */
  async function dashboardGraph(): Promise<SchemaGraph | null> {
    try {
      return await client.getGraph(true);
    } catch {
      return null;
    }
  }

  /** One widget's own query, through the normal read-only data API. */
  async function loadWidget(
    widget: DashboardWidget,
    card: HTMLElement,
  ): Promise<void> {
    const element = card.querySelector<HTMLElement>("[data-widget]");
    if (element === null) {
      return;
    }
    element.setAttribute("data-ds-status", "loading");
    element.removeAttribute("data-ds-error");
    try {
      const response = await client.getJson<WidgetQueryResponse>(
        widgetUrl(widget),
      );
      const rows = widgetRows(widget, response);
      element.setAttribute("data-bound-rows", JSON.stringify(rows));
      const total = widgetTotal(widget, response);
      if (total !== null) {
        // The real page total, so ui-table can show "Showing 1–25 of 8,860".
        element.setAttribute("data-bound-total", String(total));
      }
      element.setAttribute(
        "data-ds-status",
        rows.length === 0 ? "empty" : "ready",
      );
    } catch (error) {
      // A failed widget query stays on that widget, not in the banner.
      element.setAttribute("data-ds-status", "error");
      element.setAttribute("data-ds-error", widgetErrorMessage(error));
    }
  }

  /**
   * Renders the spec's title and interpretation panel (CV-006) above its
   * grid (after one graph fetch for column types), then loads every widget in
   * parallel. If the dashboard was cleared while the graph loaded, nothing is
   * rendered at all.
   */
  async function renderDashboard(
    spec: DashboardSpec,
    generation: number,
  ): Promise<void> {
    const graph = await dashboardGraph();
    if (generation !== dashboardGeneration) {
      // New dashboard was clicked while the graph fetched: this answer
      // belongs to a cleared dashboard, so leave the fresh results alone.
      return;
    }
    // CV-008: a new dashboard on screen ends the reading of the old one.
    cancelReading();

    const title = document.createElement("h2");
    title.className = "dashboard-title";
    title.textContent = spec.title;

    // CV-008: the read-aloud button speaks this spec's title plus the
    // summaries as they are shown; the screen hides it until the first one
    // is on screen, and there is no button at all without a synthesis.
    const spokenSummaries: Record<string, string> = {};
    const readAloud = createReadAloudButton(
      () => buildSpeech(spec, spokenSummaries),
      synthesis,
    );
    stopReading = readAloud === null ? null : readAloud.stop;

    const titleRow = document.createElement("div");
    titleRow.className = "dashboard-title-row";
    titleRow.appendChild(title);
    if (readAloud !== null) {
      titleRow.appendChild(readAloud.button);
    }

    // CV-006: the interpretation is rebuilt with every rendered spec, so a
    // follow-up answer replaces the panel; none means a hidden, empty one.
    const interpreted = createInterpretationPanel(spec.interpretation ?? null);

    dashboard = spec.widgets.map((widget) => ({
      widget,
      card: createWidgetCard(widget, graph),
    }));
    const entries = dashboard;
    results.replaceChildren(
      titleRow,
      interpreted,
      gridElement(entries.map((entry) => entry.card)),
    );
    await Promise.all(
      entries.map((entry) => loadWidget(entry.widget, entry.card)),
    );
    await loadSummaries(spec, entries, (widgetId, text) => {
      spokenSummaries[widgetId] = text;
      if (readAloud !== null) {
        readAloud.button.hidden = false;
      }
    });
  }

  /**
   * One summary pass over the rendered dashboard: load the fact formatter
   * (CV-004), mark every card pending, ask the API once, then fill each
   * card — with its own format, so fact lines read as money, percentages
   * or plain counts. A null answer means summaries are off server-side —
   * the pending notes simply disappear. A failed call is a muted note per
   * card; the widget queries and their charts are untouched. CV-008: every
   * summary text that ends up on screen also goes to onSummaryShown, which
   * feeds the read-aloud text.
   */
  async function loadSummaries(
    spec: DashboardSpec,
    entries: { widget: DashboardWidget; card: HTMLElement }[],
    onSummaryShown?: (widgetId: string, text: string) => void,
  ): Promise<void> {
    if (entries.length === 0) {
      return;
    }
    // CV-004: fact lines format through the library's formatValue; in the
    // browser this resolves from the module cache main.ts already filled.
    await loadValueFormatter();
    for (const entry of entries) {
      showSummaryPending(entry.card);
    }
    let summaries: DashboardSummaries | null;
    try {
      summaries = await client.summarizeDashboard(spec);
    } catch (error) {
      const message =
        error instanceof ApiError
          ? `Summary unavailable: ${error.message}`
          : "Summary unavailable — check that the API is reachable.";
      for (const entry of entries) {
        showSummaryFailure(entry.card, message);
      }
      return;
    }
    if (summaries === null) {
      for (const entry of entries) {
        clearSummary(entry.card);
      }
      return;
    }
    for (const entry of entries) {
      const summary = summaries.summaries[entry.widget.id];
      if (summary === undefined) {
        clearSummary(entry.card);
      } else {
        showSummary(entry.card, summary, entry.widget.format);
        const text = summary.text;
        if (
          onSummaryShown !== undefined &&
          text !== null &&
          text.trim() !== ""
        ) {
          onSummaryShown(entry.widget.id, text);
        }
      }
    }
  }

  /** One generate run: status and disabled button, then the outcome. */
  async function generate(
    retryQuestion?: string,
    retryPrevious?: DashboardSpec | null,
  ): Promise<void> {
    // A countdown that is still running belongs to this question now.
    stopVoiceCountdown();
    // CV-008: asking a new question stops the old dashboard being read aloud
    // right away — waiting for the render would let a slow or failed
    // generation keep speaking the previous dashboard.
    cancelReading();
    const question = (retryQuestion ?? questionInput.value).trim();
    if (question === "") {
      showError("Type a question first.");
      clearDashboard();
      return;
    }
    const generation = dashboardGeneration;
    generating = true;
    generateButton.setAttribute("disabled", "");
    showStatus("Building dashboard…");
    clearError();
    try {
      const result: DashboardResult = await client.generateDashboard(
        question,
        retryPrevious === undefined ? currentSpec : retryPrevious,
      );
      if (generation !== dashboardGeneration) {
        // The dashboard this answer belongs to was cleared (New dashboard)
        // while the request ran: drop it, the screen stays fresh.
        return;
      }
      if (result.spec === null) {
        // The LLM could not produce a spec: friendly banner, the validation
        // errors behind 'Show details'.
        showValidationFailure(result.errors, result.reason ?? null);
        clearDashboard();
        return;
      }
      rememberQuestion(question);
      await renderDashboard(result.spec, generation);
      if (generation !== dashboardGeneration) {
        // Cleared while the widgets and summaries loaded: the cards are gone
        // with it, so nothing of this spec becomes the dashboard to update.
        return;
      }
      // The rendered spec is what the next question updates as a follow-up.
      currentSpec = result.spec;
      updateControls();
    } catch (error) {
      if (generation !== dashboardGeneration) {
        return;
      }
      if (error instanceof ApiError && error.status === 422) {
        if (error.missingLinks.length > 0) {
          const previous = retryPrevious === undefined ? currentSpec : retryPrevious;
          clearDashboard();
          showNeedsLinkFailure(error.missingLinks, question, previous);
          return;
        }
        // A rejected spec: the body's errors as detail lines, one each; the
        // joined message stands in when the body carried none.
        showValidationFailure(
          error.errors.length > 0 ? error.errors : [error.message],
          error.reason,
        );
      } else if (error instanceof ApiError && error.status === 502) {
        // The model was unreachable or timed out: the server message as detail.
        showModelFailure(error.message);
      } else {
        // Every other failure keeps the plain single-message banner.
        showError(
          error instanceof ApiError
            ? error.message
            : "Request failed — check that the API is reachable.",
        );
      }
      clearDashboard();
    } finally {
      generating = false;
      generateButton.removeAttribute("disabled");
      clearStatus();
    }
  }

  return () => drained;
}
