# Schema to Entity — Admin Console

A plain TypeScript + Vite single-page app with **no framework** (no Angular,
React or Vue). It renders native Web Components (`ui-button`, `ui-card`,
`ui-text`, `ui-input`, `ui-dropdown`, `ui-table`, `ui-badge`, `ui-kpi`,
`ui-bar-chart`, `ui-line-chart`) from the vendored `@visual-ui/*` packages in
[`vendor/`](vendor/README.md). The app is a hash
router (`src/router.ts`) over six screens, each owning a folder under `src/`
with its logic split so the pure parts are testable without a browser:

- `<screen>/model.ts` — data shaping and validation, no DOM.
- `<screen>/screen.ts` — thin controller: fetch, wire events, build elements.
- `relationships/view.ts` — element building for that screen (the only screen
  that splits rendering out of `screen.ts`).
- `dashboard/spec.ts`, `dashboard/render.ts`, `dashboard/facts.ts`,
  `dashboard/read-aloud.ts` and `dashboard/speech.ts` — pure widget-URL
  building and row shaping, widget element building (cards, the description
  line, the summary area and its facts toggle, the interactive charts), the
  readable formatting of the checked facts, the text the **Read aloud**
  button speaks, and the microphone button of the Ask screen.
- `src/feedback.ts` and `src/theme-toggle.ts` — app-wide modules outside the
  screens: the injectable confirm-dialog/toast pair every write screen uses
  and the header's light/dark theme switch (see "Feedback: dialogs, toasts
  and badges" and "Theme and dark mode" below).
- `<screen>/__tests__/` — `node:test` suites; DOM tests run under happy-dom
  through `src/test-support/dom.ts`.

It only calls Schema to Entity's own `/api/...` endpoints with relative URLs
(see `src/api/client.ts`); it never talks to a source database.

> **Authentication:** the console has no login and no session handling yet —
> exactly like the rest of the admin API it drives. Everything it can do,
> anyone who can reach it can do. **Do not expose it beyond the local
> machine** until authentication exists: `docker-compose.yml` publishes the
> API on port 8081 of all interfaces, so on anything but a trusted network
> bind it to loopback instead (e.g. `127.0.0.1:8081:8080`).

## Screens

| Route | What it does |
| --- | --- |
| `#/ask` | Ask a question, get a dashboard. A question goes to `POST /api/dashboards/generate`, which answers with a validated LLM dashboard spec; the screen renders the spec's title and widget cards (`ui-kpi`, `ui-bar-chart`, `ui-line-chart`, `ui-table` — kpis in a row first, charts two columns wide, tables full width) and then loads every widget's own query in parallel through the normal read-only data API, so no number on screen comes from the spec. When the spec carries an interpretation, a muted **I understood** panel sits above the widgets (see below). Each card shows the widget's spec description under its title, a **Show query** toggle and, after the `POST /api/dashboards/summary` pass, a checked summary sentence with a **Facts** button toggling the numbers behind it — see the Ask section below. A failed widget keeps its failure on its card; generation failures (validation errors, an unreachable LLM) show in the screen banner. While a dashboard is on screen the button reads **Update dashboard** and each further question is sent with the current spec as `previous`, refining the dashboard in place; **New dashboard** clears it so the next question starts fresh. Clicking a point on a chart drills down (see below), and a **Read aloud** button beside the title speaks the dashboard. The last five successful questions are remembered in memory as quick-pick buttons, and a 🎤 Speak button fills the question box from speech recognition, with a
visible transcript and a cancelable countdown before it generates. |
| `#/relationships` | Lists proposed relationships grouped by status (from `GET /api/graph`) with Confirm/Reject buttons. Decisions go through `PUT /api/graph/overlay/relationships` (Undo sends status `null`) and Remove through `DELETE /api/graph/overlay/relationships`, then the document reloads. A Refresh button re-fetches (also the escape hatch for a hung request). |
| `#/links` | Form to assert a manual link between two columns (entity and column pickers are `ui-dropdown`s refilled per selection), plus the list of existing manual links with Remove buttons. Validation is local first, so an invalid pair sends no request. |
| `#/labels` | Picks an entity, then shows one card per entity/column with Label and Description inputs and Save/Clear pairs wired to `PUT`/`DELETE /api/graph/overlay/labels`. Save is disabled until a field differs from its stored value; a successful write reloads the document. |
| `#/data` | Read-only browser for the data API. Pick an entity, and a `ui-table` pages and sorts its rows (`GET /api/data/{source}/{entity}`); the table's own page-change and sort-change events drive the queries. The screen never mutates rows. |
| `#/drift` | Shows `GET /api/graph/drift` as one card per source: status, last check, and changes grouped by severity (breaking/review/additive). "Check now" re-reads, "Accept as baseline" (confirm-guarded) and "Confirm rename" act through the drift endpoints, then re-check. |

## The Ask screen

The Ask screen never runs a query of its own beyond the read-only data API: it
sends the question to `POST /api/dashboards/generate`, and the API asks the
configured LLM for a dashboard spec (JSON describing widgets and the aggregate
query behind each), validates that spec against the real schema and returns it.
The screen then renders the spec's widgets and runs each widget's query through
`GET /api/data/{source}/{entity}` or `/aggregate` — kpi, bar-chart and
line-chart widgets aggregate, table widgets page rows (25 by default). The LLM
never produces numbers, HTML or SQL, only the spec, and a spec that does not
validate is shown as the errors that rejected it.

If generation returns `422` with `missingLinks`, the Ask screen shows an **A link is
needed** card instead of only a raw validation error. It names the column that needs
another relationship, lists proposed links (or says that none was suggested), and
offers **Confirm link and retry** for each candidate. Confirmation is a user action:
the console confirms the relationship through the graph API and retries the original
question; the LLM never confirms a link. **Pick a different link** / **Open
Relationships** provides the manual review path.

Once a dashboard is on screen the button reads **Update dashboard**: each
question is then sent with the current spec as `previous`, and the API returns
the complete updated spec (unchanged widgets keep their ids), so "add refunds"
or "make it quarterly" refine the dashboard in place. **New dashboard**
clears the current spec and the results so the next question starts a fresh
dashboard; an answer still arriving for the dashboard just cleared is dropped
rather than redrawn.

### Widget cards and data summaries

Widgets render in one grid: the KPI tiles share a full-width row at the top,
charts take the next rows two columns wide (one column below 900px) with a
fixed 280px drawing height, and tables span the full width; each group keeps
its spec order. The screen fetches the schema graph **once per dashboard** to
type the table columns (NUMBER as numbers, DATE/TIMESTAMP as dates, BOOLEAN as
explicit text, and — when the widget formats currency — money-named NUMBER
columns as currency); a graph failure just leaves the columns plain. Bar and
line charts carry the `interactive` attribute, so their points respond to
clicks (see "Drilling down from a chart" below). Each widget card is a `ui-card` titled
with the widget title; the spec's `description`, when present, shows under the
title as muted text, and a footer row at the card's right edge holds the
card's buttons: **Show query** toggles the read-only URL the tile actually
fetches, and (once summaries arrive) **Facts** sits beside it. The bound
page total of a table (`data-bound-total`) lets `ui-table` show its
"Showing 1–25 of 8,860" line.

Once every widget on the dashboard has its data, the screen calls
`POST /api/dashboards/summary` **once for the whole dashboard**, with
"Writing summaries…" on each card while that call runs. Each widget then
shows one short sentence plus the **facts** the server computed from the
widget's own rows (totals, highest, lowest, points, trend changes), every
number of which the API matched back against those facts before answering
(see "Dashboards" in api/README.md). The sentence comes with a **Facts**
button that toggles a plain-text list of the checked numbers. When the API
dropped a summary because it mentioned a number no fact backed, the console
shows the fact list directly instead, without the button — the checked
numbers survive a bad sentence. If summaries are switched off server-side
(`schema-to-entity.dashboard-summaries-enabled`, off by default in the
starter; the demo ships it on, see the environment list below), the call
answers `404`, the console treats that as "no summaries" and the notes
quietly disappear. A failed call is a small muted note per card: charts and
tables are never hidden because a summary failed.

### Readable facts

Fact lines are formatted for a reader by `dashboard/facts.ts`, not dumped
as raw `sum_amount_total 8420000` pairs. Known fact names read as words
(`FACT_LABELS`: Value, Rows, Total, Highest, Lowest, Points, First, Last,
Top share, Change, Biggest increase, Biggest decrease — matched exactly or
on a trailing segment, since the server names a chart fact after its
measure), and each number is printed by what it means: `_pct` facts as
percentage points ("Top share: 46.2%"), `change_pct` with its sign
("Change: +153%", "-4.1%"), row and point counts as plain integers, and
everything else through the library's `formatValue` in the widget's own
format — currency as "Total: $40,666,508.72", numbers as "1,234.5". A fact
with a point label reads "Highest: Nov 2026 — $2,708,725.63". The screen
loads the library formatter (`loadValueFormatter`, resolved from the module
cache in the browser) before drawing summaries; until it is in place,
`formatFact` uses a fixed mirror of the library's exact style, so an
unprimed formatter can never print a differently shaped number.

### The interpretation panel

When the spec carries an interpretation (see "Dashboards" in
api/README.md), a muted panel sits above the widget grid: **"I
understood:"** followed by the restated question, one small neutral
outline `ui-badge` per plain-language filter plus the breakdown, and a
short muted **"Assuming:"** list when the answer named assumptions. The
text is bounded plain display text checked by the spec validator, and
every line reaches the DOM through `textContent` or a `ui-badge` label —
never `innerHTML`. The panel is hidden entirely when the spec has no
interpretation (older answers, or ones that omitted it), and because the
whole dashboard is rebuilt per answer, a follow-up replaces the panel
with the updated spec's interpretation.

### Drilling down from a chart

Bar and line charts are built with the vendored components' `interactive`
attribute, so clicking (or keyboard-activating) a point dispatches a
bubbling `point-click` event carrying `{category, label, field, value,
index}`. One delegated listener on the results area turns a click into
the question **"Break down <widget title> for <label>"** (the event's
axis-formatted label, falling back to the raw category), puts it in the
question box and generates it exactly like an **Update dashboard** press
— a follow-up on the current spec, so the interpretation panel and the
summaries refresh with the answer. Clicks are ignored while a dashboard
is still being built, and events that come from no chart on screen or
carry no usable label do nothing.

### Reading the dashboard aloud

A ghost **Read aloud** button shares the title row beside the dashboard
title and speaks the dashboard through the browser's own speech synthesis
(`dashboard/read-aloud.ts`) — no audio files, no server round-trip. The
spoken text is the title, then the summaries currently on screen in
widget order, numbers exactly as written (they were already checked
against the real queries); widgets without a summary are skipped. The
button appears only once the summary pass has shown its first summary and
only when the runtime offers `speechSynthesis` at all (happy-dom does
not, so tests inject a fake). While a reading runs the button reads
**Stop** and pressing it cancels; starting a new question, a new
dashboard or a drill-down cancels whatever was being read, and an
utterance that finishes or errors on its own returns the label to
**Read aloud** so the button never sticks on a silence.

### Voice input

The 🎤 Speak button uses the browser's built-in speech recognition
(`SpeechRecognition` / `webkitSpeechRecognition`). That API:

- is only available on **localhost or https** — an http origin other than
  localhost has no microphone access;
- is implemented in **Chrome and Edge**; Firefox and Safari do not offer it,
  and neither does the happy-dom test DOM, so the button is simply hidden
  when recognition is unavailable (the screen keeps its layout).

Clicking the button starts listening — it reads **Listening…** and pressing it
again stops — and interim results stream the words into the question box while
speaking. When recognition ends the final transcript sits in the box under a
**Generating in 3…** countdown (one second per step) with a **Cancel** ghost
button; at zero the question generates exactly like a typed one (a follow-up
while a dashboard is on screen). Typing in or focusing the question box, or
pressing Cancel, stops the countdown and leaves the text for editing. The
countdown runs on injectable timers (`startAsk`'s `AskTimers` argument) so
tests can fake its seconds. The console holds no audio and no transcripts:
recognition happens entirely in the browser. Nothing preprocesses the words —
the transcript goes to the API as typed, and it is the generation prompt that
knows questions may be spoken: it tells the model to ignore filler words and
politeness and to turn relative dates ("last quarter", "past 90 days") into
exact date filters using today's date (see "The prompt" in api/README.md).

### Pointing the dashboard LLM at a local llama.cpp server

The console only talks to the Schema to Entity API; which LLM answers the
questions is **API configuration** (`schema-to-entity.dashboard-llm-*`, see
api/README.md, "Dashboards"). The demo defaults it to
`http://localhost:8080/v1` and sends the question plus the schema summary
(table and column names, labels, descriptions — no row data) there, so use a
local or otherwise trusted server. With llama.cpp:

```bash
llama-server -m your-model.gguf --port 8080   # serves the OpenAI-compatible /v1 API
```

The demo's `application.yml` picks the settings up from environment variables,
so nothing needs editing for the default:

- `DASHBOARD_LLM_URL` (default `http://localhost:8080/v1`) — base URL of any
  OpenAI-compatible chat completions server (llama.cpp, vLLM, Ollama, OpenAI).
- `DASHBOARD_LLM_MODEL` — optional model name sent with each request.
- `DASHBOARD_LLM_API_KEY` — optional bearer token.
- `DASHBOARD_SUMMARIES_ENABLED` (default `true`) — set it to `false` and the
  API answers `404` to `POST /api/dashboards/summary`; the Ask screen then
  skips per-widget data summaries silently.

Under docker-compose the API runs in a container, so the compose file points
`DASHBOARD_LLM_URL` at the host via `http://host.docker.internal:8080/v1` by
default; run `llama-server` on the host port 8080 or set the variable to your
server's address.

## Feedback: dialogs, toasts and badges

Every screen talks back through the shared `src/feedback.ts`, which wraps the
vendored library's `confirmDialog` and `showToast` behind one injectable
`ScreenFeedback` parameter (`{ confirm, notify }`) so DOM tests can hand in
fakes instead of a live modal or real toast timers. In the browser both reach
the library through a dynamic import that resolves from the module cache
`main.ts` already filled.

- **Dialogs:** destructive or consequential actions ask through the modal
  `ui-dialog` (`confirmDialog({heading, message, confirmLabel, cancelLabel,
  tone})`, resolving `Promise<boolean>`) instead of `window.confirm`. The
  drift screen's **Accept as baseline** is the confirm-guarded one — heading
  "Accept new baseline?" with the report's fingerprint message, default tone
  — and declining sends no request at all.
- **Toasts:** every successful write answers with a short success-toned toast
  on the shared `ui-toaster`: "Relationship confirmed", "Relationship
  rejected", "Decision cleared", "Relationship removed", "Link created",
  "Link removed", "Label saved", "Label cleared", "Baseline accepted",
  "Rename confirmed". Errors never toast — each screen keeps them in its own
  inline error area.
- **Badges:** `ui-badge` pills carry review state: on the relationships
  screen every card shows its status in the review tone (Proposed `warning`,
  Confirmed `success`, Declared `neutral`, Rejected `danger`) plus a neutral
  outline origin badge; the drift screen heads each change group with its
  severity badge (`BREAKING` danger, `REVIEW` warning, `ADDITIVE` neutral);
  and the Ask screen's interpretation panel uses neutral outline badges for
  the filters and breakdown. Labels arrive as attributes and the component
  renders them as text, never HTML.

## Theme and dark mode

`main.ts` applies the library's `installNeutralTheme()` — the black-and-white
theme tokens — before the first render, so the whole console paints through
them. The tokens react to a `data-theme` attribute on `<html>`, and
`src/theme-toggle.ts` owns it: a ghost `ui-button` in the app header labelled
with the theme it would switch to ("Dark mode" / "Light mode", with an
`aria-label` describing the switch: "Switch to the dark theme" /
"Switch to the light theme"). On load the saved choice is applied, falling
back to the system preference (`prefers-color-scheme`); pressing the button
flips `data-theme` between `light` and `dark` and remembers the choice in
`localStorage` under `console-theme`. Storage access is wrapped in try/catch,
so private mode or blocked storage costs only a non-remembering toggle, never
a broken page.

## Running in Docker

The console is built inside the API image (`Dockerfile`) and served by Spring
Boot from `classpath:/static/console/`, same origin as the API:

```bash
docker-compose up --build
```

Then open **http://localhost:8081/console/**.

## Running in development

The Vite dev server runs outside Docker and proxies `/api` so no CORS setup
is needed:

```bash
npm --prefix console install   # installs the vendored @visual-ui tarballs
npm --prefix console run dev   # or: cd console && npm run dev
```

Open **http://localhost:5174/console/** (the app is served under its base
path `/console/`, not the root). The proxy targets `http://localhost:8081`
by default; set `CONSOLE_API_URL` to point at another API instance:

```bash
CONSOLE_API_URL=http://localhost:9090 npm --prefix console run dev
```

Other scripts (all via `npm --prefix console run <name>` or inside `console/`):

- `build` — type-checks (`tsc --noEmit`) and emits the bundle to `dist/`.
- `preview` — serves the built bundle through Vite.
- `test` — see below.

Requires Node >= 22.12 (see `engines` in `package.json`).

## Tests

```bash
npm --prefix console test
```

This compiles `src/` with `tsconfig.test.json` into `dist-test/` and runs
`node --test "dist-test/**/*.test.js"`. Tests use `node:test` and
`node:assert`; tests that need a DOM use happy-dom via
`src/test-support/dom.ts`. Test files live in `__tests__` folders next to the
code they cover.

## Upgrading the vendored UI library

The four `@visual-ui/*` packages come from the native-ui-library repository
(`visual-ui-builder`) as tarballs pinned in `vendor/` and installed with
`file:vendor/<name>.tgz` dependencies, so the console never depends on a
private registry for `@visual-ui`. The dev dependencies (`vite`,
`typescript`, `happy-dom`, `@types/node`) still come from npm, so a normal
registry (or a warm cache) is required for `npm install` and `npm ci`,
including the Docker build. To upgrade (also documented in
[`vendor/README.md`](vendor/README.md)):

1. In the library repo, run `npm run pack:packages`.
2. Copy the four tarballs from its `release/` folder into `console/vendor/`.
3. Update the file names in `console/package.json` if the version changed.
4. Run `npm install` in `console/` (refreshes `package-lock.json`), then
   `npm test` and `npm run build` here to verify.

The currently vendored version is **0.4.0**. The console builds on what it
adds: the neutral theme (`installNeutralTheme()`, see "Theme and dark mode"),
`ui-badge`, `confirmDialog` and `showToast` (see "Feedback: dialogs, toasts
and badges"), and the charts' `interactive` attribute with its `point-click`
event (see "Drilling down from a chart").
