# Known Issues

Findings from building JSON metadata from the live database schema and verifying that
real entities can be created from it.

> **Note (November 2026):** the project is now read-only. The Spring metadata exporter
> and the Hibernate entity runtime it fed are gone, so the "Verified working" section and
> issues 1-3 below are kept as history only.

## Verified working (historical)

The generated JSON was fed to the real consumer (the deleted
`spring-example` `DynamicEntityMappingConfig.SpringMetadataHbmReader`, reconstructed
verbatim from commit `0678801`) and run against the live Postgres container with
`ddl-auto=validate`:

- `SessionFactory` builds; all 4 entities validate against the real DDL.
- All 4 entities `SELECT` real rows.
- `get()` works by `Long` id, by `String` id (`DynamicSession`), and by composite id
  (`DynamicPostTag`).
- `INSERT` works and the `bigserial` identity generator assigns the id, confirming
  `"generator": "identity"` is correct for the driver's `bigserial` reporting.
- `UPDATE` and `DELETE` both work.
- Types round-trip correctly: `jsonb` to String, `bpchar(64)`, `numeric(12,2)` to
  BigDecimal, `timestamp` to Date, `bigserial` to Long.

All issues below are therefore *not* blocking entity creation from the JSON.

## Issues

### 1. One-to-many collection navigation throws ConcurrentModificationException

**Impact:** Navigating an inverse collection, e.g. `DynamicUser.posts`, fails at runtime.
Scalar properties, ids, and many-to-one associations are unaffected.

**Cause:** The consumer's HBM writer emits `<set><key>` for a one-to-many. hbm.xml
requires `<key-many-to-one>` there. The failure surfaces as recursion inside Hibernate's
dynamic-map collection handling:

```
org.hibernate.collection.spi.PersistentSet.injectLoadedState
  -> PersistentSet.hashCode
  -> ...CollectionLoaderSingleKey.load
  -> finishLoadingCollections
  -> injectLoadedState   (ConcurrentModificationException)
```

**Not a JSON defect.** The JSON correctly records that `DynamicUser` has a one-to-many
`posts` targeting `DynamicPost` keyed on `author_id`. The HBM writer is what is wrong.

**Status:** Closed - no longer applicable (read-only product; the exporter was removed).

### 2. A table with no primary key cannot become an entity

**Impact:** Hibernate requires an identifier, so PK-less tables have no valid entity.

**Handling:** The transformer emits `"primaryKey": {"synthetic": true}`
(`api/src/main/java/com/example/dynamicmeta/SpringMetadataTransformer.java:108`) and the
consumer rejects it with a clear message. This was a bug: the transformer previously
emitted `"primaryKey": null`, which the consumer would have rendered as `<id name="" .../>`
— silently invalid mappings instead of a diagnosable failure. Fixed, with a test.

**Status:** Closed - no longer applicable (read-only product; the exporter was removed).

### 3. Nothing in the repo consumes the generated JSON

**Impact:** The JSON is produced but unused. There is no code path that turns it into
entities, and no CRUD API. Entity creation was only verifiable by reconstructing the
deleted consumer from git history.

**Status:** Closed - no longer applicable (read-only product; the exporter was removed).

### 4. Postgres `text` columns surface as `text(2147483647)`

**Impact:** Cosmetic and confusing in the API response and the UI's raw JSON panel.

**Cause:** `SchemaDiscoveryService.displayType()` appends `COLUMN_SIZE` for any column the driver reports as `VARCHAR`. Postgres reports `text` columns that way, with a size of 2^31-1.

**Not a mapping defect:** the transformer discards the bogus length, and metadata generated from the live schema is byte-identical to metadata generated from the sample schema.

**Status:** Fixed.

### 5. `db/init/*.sql` only runs on an empty Postgres data directory

**Impact:** Editing `db/init/01-schema.sql` has no effect on an existing `postgres_data`
volume. Postgres logs `Skipping initialization` and the schema silently stays stale.
This caused an empty schema that looked like a discovery bug.

**Workaround:** `docker compose down -v` then `docker compose up -d`. This drops the
volume and all its data. Consider an explicit migration step if the schema needs to
change repeatedly.

### 6. Security: unauthenticated arbitrary database connections

**Impact:** `POST /api/schema/extract-postgres` accepts a caller-supplied connection
string with credentials and opens it. The API serves it directly, e.g.
`http://localhost:8081/api/schema/extract-postgres` in the bundled compose, and the
console is served same-origin at `/console/`, so any same-origin caller can reach it
with no authentication. `schema-to-entity.explicit-connections-enabled` disables it
and now defaults to `false` (FX-008), but `demo/src/main/resources/application.yml`
still sets it to `true` for local development, so the demo endpoint remains exposed
when unauthenticated.

**Mitigations in place:**

| Control | Setting / Mechanism | Default |
|---|---|---|
| Toggle | `schema-to-entity.explicit-connections-enabled` | `false` (demo sets `true` for local development; keep off or behind auth in production) |
| Host allowlist | `schema-to-entity.allowed-hosts` (exact + `*` wildcard patterns) | `[]` (any host) |
| URL parameter allowlist | Hard-coded in `ConnectionPolicy` (JDBC-specific params only) | — |
| Embedded DB rule | `schema-to-entity.allow-embedded-databases` blocks H2 `mem:`/`file:` etc. | `false` |
| Concurrency limit | `schema-to-entity.max-concurrent-explicit-connections` | 4 |
| Secret redaction | `ErrorSecretRedactor` on all error responses | always on |
| Timeouts | `connect-timeout` (10 s) / `socket-timeout` (60 s) | — |
| Read-only | Connections opened with read-only flag where the driver supports it | — |

**What remains:** No authentication or authorization. Any caller that can reach the
endpoint can supply credentials and query arbitrary databases (within the policy limits
above). Require authentication and authorization before any non-local deployment.

### 7. Build output was committed to git

**Impact:** `api/target/**` and `ui/ngserve.log` were tracked, so every build produced
spurious diffs. There was no root `.gitignore` (only `ui/.gitignore`).

**Status:** Fixed. Root `.gitignore` added and the 29 tracked files untracked with
`git rm --cached`. Fixed.

### 8. Security: the data API has no authentication

**Impact:** `/api/data/**` has no authentication or authorization of its own. Any
caller that can reach the API can list the entities of every configured source and
read their rows. There is no per-source access control: anything configured as a
source is readable by anyone who can reach the API.

**Mitigations in place:**

| Control | Setting / Mechanism | Default |
|---|---|---|
| Read-only | Only `SELECT`/`SELECT COUNT(*)` is generated; pools are read-only | always on |
| CORS | `schema-to-entity.data-allowed-origins` limits browser origins | `[]` (no CORS headers) |
| Schema cache | Per-source discovery is cached and bounded | `10m` |
| Secret redaction | Error messages pass through `SecretRedactor` | always on |

**What remains:** No authentication or authorization. Require authentication before
any non-local deployment and give each source a `SELECT`-only database account. See
the "Database accounts" and "Named data sources" sections of `api/README.md`.

### 9. Security: the graph and overlay endpoints have no authentication

**Impact:** `/api/graph/**` has no authentication or authorization of its own — it is
unauthenticated like the rest of the admin API (`/api/schema/**`, `/api/data/**`).
The combined document names every configured source, its entities, columns and
relationships, and the overlay endpoints accept edits: labels, relationship
decisions and manual relationships. Any caller that can reach the API can read the
document and write overlay edits.

**Mitigations in place:**

| Control | Setting / Mechanism | Default |
|---|---|---|
| Toggle | `schema-to-entity.graph-enabled` | `false` |
| Dependency | Graph beans also require `data-api-enabled: true` | `false` |
| CORS | Graph endpoints receive no CORS mapping — only `/api/data/**` does | always on |
| Read-only sources | Pools are read-only; nothing in the graph path writes to any source database | always on |
| Secret redaction | Error responses pass through the secret redactor; an unavailable source reports a generic error, never a driver message | always on |
| Overlay bounds | Labels ≤ 200 chars, descriptions ≤ 2000, decisions limited to `confirmed`/`rejected` | always on |

**What remains:** No authentication or authorization. Require authentication before
any non-local deployment, exactly as for `/api/schema/extract` (issue 6) and
`/api/data/**` (issue 8).

### 10. The overlay is a local file, not shared between instances

**Impact:** Overlay edits (labels, relationship decisions, manual relationships) are
stored in a single JSON file on the server's local disk,
`schema-to-entity.overlay-file` (default `./schema-overlay.json`). Run more than one
instance of the host application and each keeps its own overlay: an edit made
through one instance does not appear in another, the file is not replicated, and it
is not backed up beyond the file system it sits on.

**Workaround:** Give instances of one deployment the same mounted volume as the
overlay path — they will then share the file, though concurrent writers on different
hosts can still lose an edit, because the store is last-writer-wins per save.

**Status:** Open by design for this stage. A multi-instance deployment that needs
consistent overlays requires a shared store (a database table or object storage)
behind `OverlayStore`; the local file is the simplest store that survives
rediscovery and restarts.

### 11. Security: the drift endpoints have no authentication

**Impact:** `/api/graph/drift/**` has no authentication or authorization of its own — it
is unauthenticated exactly like the rest of the admin API (`/api/schema/**`,
`/api/data/**`, `/api/graph/**`). A drift report names every configured source and the
structure of its tables, columns, keys and declared foreign keys, and the two `POST`
endpoints accept writes: `{source}/accept` replaces the accepted baseline a reviewer is
told to trust, and `{source}/renames` rewrites overlay ids. Any caller that can reach the
API can read the reports and rewrite the review state, which is how a baseline gets
"accepted" by someone who never reviewed anything.

**Mitigations in place:**

| Control | Setting / Mechanism | Default |
|---|---|---|
| Toggle | `schema-to-entity.graph-enabled` (drift is registered with the graph) | `false` |
| Dependency | Drift beans also require `data-api-enabled: true` | `false` |
| CORS | Drift endpoints receive no CORS mapping — only `/api/data/**` does | always on |
| Read-only sources | A check only reads JDBC metadata; nothing in the drift path writes to any source database | always on |
| Accept guard | An `accept` must repeat the fingerprint the last check showed; a stale one is `409`, so an unreviewed schema cannot be confirmed by a racing caller | always on |
| Secret redaction | Error responses pass through `SecretRedactor`; an unavailable source reports a generic error, never a driver message | always on |
| Source check | Unknown source names are `404` before anything is read, written or remembered | always on |

**What remains:** No authentication or authorization. Require authentication before any
non-local deployment, as for `/api/schema/extract` (issue 6), `/api/data/**` (issue 8) and
`/api/graph/**` (issue 9). In the bundled demo, `graph-enabled: true` and
`drift-check-interval: 15m` mean the reports exist and the endpoints are reachable locally;
keep that combination off the public internet.

### 12. Baseline snapshots are local files, not shared between instances

**Impact:** The accepted baseline of each source is one JSON file per source under
`schema-to-entity.snapshot-dir` (default `./snapshots`), with superseded baselines in
`history/<source>/` (the ten newest kept). Like the overlay (issue 10), this is a local
file system, not a shared store: run more than one instance and each keeps its own
baselines and its own review history, so one instance can be reporting drift against a
baseline another instance never accepted. The in-memory reports go further — they live in
`DriftService`, so a restart (or a different instance) clears them while the files on disk
remain, and an `accept` before the first check in that process is `409`.

**Workaround:** Give the instances of one deployment the same mounted volume as
`snapshot-dir` — the bundled `docker-compose.yml` puts it at `/data/snapshots` on the
`overlay_data` volume, next to `/data/schema-overlay.json`. They then share the baselines,
though concurrent writers on different hosts can still lose a save, because
`SnapshotStore` is last-writer-wins per save and the checks are serialized per source only
within one process.

**Status:** Open by design for this stage, same as the overlay. A multi-instance
deployment that needs one review history needs a shared store behind `SnapshotStore`.
Deliberately left as-is: a baseline file that exists but cannot be read is reported as an
error naming the file and is never deleted or overwritten automatically, so a damaged or
foreign baseline stops the check instead of being silently re-baselined.

### 13. Security: page endpoints have no authentication

**Impact:** `/api/pages/**` shares the admin API's missing authentication and
authorization. When `schema-to-entity.pages-enabled=true`, any caller that can reach it
can read stored visual-ui documents and their extracted dependencies, replace or delete
pages, and query their schema compatibility. Page documents can reveal UI structure and
the source, entity and column ids used by components.

The endpoints accept browser writes (`PUT` and `DELETE`) from origins listed in
`schema-to-entity.page-allowed-origins`. CORS only limits browser origins; it is not
authentication and does not stop direct HTTP clients. The default origin list is empty,
and page storage itself is disabled by default. Page operations only write files under
`pages-dir`; they never render documents or write to a source database.

**What remains:** Protect `/api/pages/**` with authentication and authorization before
any non-local deployment, and allow only trusted builder origins. The bundled demo enables
pages and allows `http://localhost:5173` for visual-ui examples and the builder dev server.

### 14. Security: LLM and MCP endpoints have no authentication

**Impact:** `/api/llm/schema` and the demo's streamable HTTP MCP endpoint at `/mcp` have
no authentication or authorization of their own. Anyone who can reach them can inspect
the visible schema and use the MCP tools to issue bounded read-only queries against every
configured source. In addition, requesting `/api/llm/schema?values=true` (or calling
`schema_summary` with `includeValues=true`) can reveal real distinct text values, not just
metadata; those values may contain customer or other sensitive data.

**Mitigations in place:** Both features depend on `schema-to-entity.llm-enabled`, which
defaults to `false` in the starter. Queries contain only cached-schema `SELECT` statements,
use bound parameters, respect hidden columns, row caps and query timeouts, and cannot
write to a source. The bundled demo deliberately enables LLM and MCP access for local use.

**What remains:** Put authentication and per-source authorization in front of both paths
before non-local deployment. Keep `values=false` unless the authenticated caller is
allowed to see sampled data values; network isolation alone does not make those values
non-sensitive.

### 15. Spring Boot 3.5 is past open-source support

**Impact:** Spring Boot 3.5 reached the end of its open-source support period in June
2026. This starter and demo currently use Spring Boot 3.5, so community maintenance and
security fixes are no longer expected on that line. Spring AI 2.x requires Spring Boot 4,
so upgrading Spring AI is also a Boot major-version migration rather than a standalone
dependency bump.

**Status:** Open. Plan and test a Spring Boot 4 migration before moving to Spring AI 2.x;
until then, use an appropriately supported commercial Spring Boot 3.5 distribution or
accept and manage the lifecycle risk explicitly.

### 16. Dashboard questions go to the configured LLM server, and a valid spec can still measure the wrong thing

**Impact:** Generating a dashboard (`POST /api/dashboards/generate`) sends two things to
`schema-to-entity.dashboard-llm-url`: the user's question, and the compact schema summary
of every configured source — table and column names, overlay labels and descriptions.
No row data and no sampled values are sent (the prompt never uses `values=true`), but the
schema structure itself may be sensitive. A **follow-up** request also carries the current
spec — the widget definitions already derived from that schema — as `previous`. And
`POST /api/dashboards/summary` sends, per widget, its title, description and its
**aggregated facts**: the small list of labels and numbers the server computed from the
widget's own query result (totals, highest, lowest, point counts, trend changes) — facts,
not raw rows. Anyone who can reach the endpoint can make the
server send that content to the configured server, and the endpoint has no authentication
of its own — like the rest of the admin API (issues 8, 9, 11, 13, 14). Use a **local or
otherwise trusted** LLM server; the demo defaults to `http://localhost:8080/v1`
(`DASHBOARD_LLM_URL`) precisely so nothing leaves the machine.

**Mitigations in place:**

| Control | Setting / Mechanism | Default |
|---|---|---|
| Toggle | `schema-to-entity.dashboard-enabled` (also requires `llm-enabled`) | `false` |
| No row data | The prompt sends only the schema summary (names, labels, descriptions) and the question; sampled values are never included | always on |
| Spec only | The LLM returns a JSON spec; it never produces numbers, HTML or SQL | always on |
| Validation | Every widget is turned into the parameter map the data endpoints receive and run through the real parsers against the cached schema before the spec is served; a second failed answer returns `422` with the errors | always on |
| Facts only | The summary prompt (used by `/api/dashboards/summary`) sends each widget's aggregated facts — labels and numbers computed from its rows — never the rows themselves | always on |
| Number check | A summary survives only when every number it mentions is backed by that widget's facts (within 1% of a fact value, scaled thousands/millions/billions only when the text writes the scale, years and days of month only when a fact label carries them); a failing summary is dropped and the facts are still returned | always on |
| Read-only | Widgets fetch later through the normal read-only data API; nothing in the dashboard path writes to a source | always on |
| Secret redaction | The API key is redacted from chat error messages | always on |

**What remains — two things:**

1. **No authentication.** Put authentication in front of the dashboard endpoint before any
   non-local deployment, as for `/api/data/**` and `/api/llm/**`.
2. **A valid spec can still be the wrong metric.** Validation proves a widget's query *can*
   run — the entity, columns, filters and output names all exist — not that it measures what
   the question meant. The LLM can, for example, answer "revenue" by counting **unpaid**
   invoices or summing the wrong column, and the spec passes. The dashboard then faithfully
   displays an incorrect number, which is worse than an error because nothing flags it.
   The summary number check catches **invented** numbers — a sentence quoting a figure no
   fact backs never reaches the caller — but it cannot catch a **wrong interpretation**: a
   fully backed summary still confidently explains whatever the spec chose to measure. A
   planned **metrics layer** — semantic definitions of metrics (revenue, active users,
   …) attached to entities and columns, which the LLM picks from instead of composing
   its own group/metric pairs — is how this will be addressed.

### 17. Related filters and groups follow one link only

**Impact:** A related group (`fk_column->target_column`) and a related filter
(`operator.fk_column->target_column`) resolve exactly **one** relationship out of the
queried entity. There is no multi-hop path: `invoices` cannot be grouped or filtered by
anything on `operations.employees`, because reaching an employee takes two links
(`invoices.customer_id -> sales.customers.sales_rep_id -> operations.employees`) and each
key is allowed at most one `->` — both parsers reject a second arrow ("at most one '->' is
allowed"). The same single-link rule applies to row-query `expand`.

**Workaround:** when a direct column pair exists, assert it as a manual relationship on the
Links screen so one hop becomes usable; otherwise compose the path as two reads — query the
intermediate table for the ids it matches, then filter the base query on its own link column.

**Status:** Open by design. Validating, joining and cross-database-merging one declared or
confirmed link is simple and bounded; arbitrary join paths would need a query planner and a
cost guard that a read-only API should not grow here.

### 18. Group output names keep the database's spelling, so upper-case databases can render an empty chart

**Impact:** On a database that reports names in upper case (Oracle, H2, or one created with
quoted upper-case identifiers) a generated dashboard can pass validation, run its queries
with real rows, and still show empty charts.

**Cause:** The spec validator matches a widget's `x`/`y` (and `sort`) output names against the
query **case-insensitively**, but the rows the endpoint returns carry output names built from
the database's **discovered spelling**: a plain bucket group is `CREATED_AT_month` on H2, a
related group is `ORDER_ID_order_date_month` (the link column keeps the entity's spelling;
only the target column and bucket are lower-cased). Metric aliases are lower-cased, so
`sum_amount` always matches. When the model writes the lower-case name — which is what the
schema summary and every example show — the spec validates, but the browser's row lookup for
that key finds nothing and the widget renders empty.

**Why the demo does not show it:** the bundled sources are PostgreSQL and MySQL, which fold
unquoted names to lower case, so discovered spelling equals what the model writes. The
starter's H2 tests report the upper-case keys (`DEPARTMENT_ID_name`) and document the
behaviour.

**Status:** Open. The candidates are returning rows under canonical lower-case names, or
resolving widget `x`/`y` case-insensitively in the console; neither is implemented.

## Caveats on the above

The repo has no Hibernate dependency. All Hibernate findings (issue 1, and the successful
verification) came from a scratch harness using `hibernate-core` 6.6.18.Final against
Postgres 15.19. Treat version-specific Hibernate behaviour as indicative until the real
dependency is pinned in the project.
