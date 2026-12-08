# Schema to Entity — Admin Console

A plain TypeScript + Vite single-page app with **no framework** (no Angular,
React or Vue). It renders native Web Components (`ui-button`, `ui-card`,
`ui-text`, `ui-input`, `ui-dropdown`, `ui-table`, `ui-kpi`, `ui-bar-chart`,
`ui-line-chart`) from the vendored `@visual-ui/*` packages in
[`vendor/`](vendor/README.md). The app is a hash
router (`src/router.ts`) over six screens, each owning a folder under `src/`
with its logic split so the pure parts are testable without a browser:

- `<screen>/model.ts` — data shaping and validation, no DOM.
- `<screen>/screen.ts` — thin controller: fetch, wire events, build elements.
- `relationships/view.ts` — element building for that screen (the only screen
  that splits rendering out of `screen.ts`).
- `dashboard/spec.ts`, `dashboard/render.ts` and `dashboard/speech.ts` — pure
  widget-URL building and row shaping, widget element building (cards, the
  description line, the summary area and its facts toggle), and the
  microphone button of the Ask screen.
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
| `#/ask` | Ask a question, get a dashboard. A question goes to `POST /api/dashboards/generate`, which answers with a validated LLM dashboard spec; the screen renders the spec's title and widget cards (`ui-kpi`, `ui-bar-chart`, `ui-line-chart`, `ui-table` — kpis in a row first, charts two columns wide, tables full width) and then loads every widget's own query in parallel through the normal read-only data API, so no number on screen comes from the spec. Each card shows the widget's spec description under its title, a **Show query** toggle and, after the `POST /api/dashboards/summary` pass, a checked summary sentence with a **Facts** button toggling the numbers behind it — see the Ask section below. A failed widget keeps its failure on its card; generation failures (validation errors, an unreachable LLM) show in the screen banner. While a dashboard is on screen the button reads **Update dashboard** and each further question is sent with the current spec as `previous`, refining the dashboard in place; **New dashboard** clears it so the next question starts fresh. The last five successful questions are remembered in memory as quick-pick buttons, and a 🎤 Speak button fills the question box from speech recognition, with a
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
fixed 280px drawing height, and tables span the full width. The screen
fetches the schema graph **once per dashboard** to type the table columns
(NUMBER as numbers, DATE/TIMESTAMP as dates, and — when the widget formats
currency — money-named NUMBER columns as currency); a graph failure just
leaves the columns plain. Each widget card is a `ui-card` titled with the
widget title; the spec's `description`, when present, shows under the title
as muted text, and a footer row at the card's right edge holds the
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
recognition happens entirely in the browser.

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

The currently vendored version is **0.4.0**, whose neutral theme
(`installNeutralTheme()`) is applied by `src/main.ts`; the light/dark switch
lives in `src/theme-toggle.ts` — a ghost `ui-button` in the header that flips
`data-theme` on `<html>` and remembers the choice in `localStorage` (falling
back to the system preference).
