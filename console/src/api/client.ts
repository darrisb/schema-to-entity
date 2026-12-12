/**
 * CN-002: typed client for the Schema to Entity endpoints the console uses.
 *
 * Every URL is relative (/api/…) so the dev-server proxy and any mounted
 * deployment work unchanged. The client touches no DOM and takes fetch as an
 * injectable, so tests run it under plain node --test with a fake. Non-2xx
 * responses throw ApiError carrying the JSON body's message/error field when
 * present; 204 responses resolve to undefined. Requests that send JSON set
 * Content-Type: application/json.
 */

import type {
  AggregateResult,
  DashboardSpec,
  DashboardSummaries,
  DataPage,
  DriftReport,
  DashboardResult,
  EntityDescriptor,
  MissingLink,
  MissingLinkCandidate,
  RelationshipStatus,
  SchemaGraph,
} from "./types.js";

/** The fetch shape the client needs: relative URL strings and a Response. */
export type FetchImpl = (input: string, init?: RequestInit) => Promise<Response>;

/**
 * A non-2xx response; message comes from the body or falls back to the status
 * text. A 422 from the dashboard endpoints also carries the body's validation
 * errors as a list, so callers can show them one per line instead of only the
 * joined message; every other failure has an empty list.
 */
export class ApiError extends Error {
  readonly status: number;
  readonly errors: readonly string[];
  readonly missingLinks: readonly MissingLink[];
  readonly reason: string | null;

  constructor(
    status: number,
    message: string,
    errors: readonly string[] = [],
    missingLinks: readonly MissingLink[] = [],
    reason: string | null = null,
  ) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.errors = errors;
    this.missingLinks = missingLinks;
    this.reason = reason;
  }
}

/** Paging and sorting for one data query (QueryParameterParser names). */
export interface QueryOptions {
  limit?: number;
  offset?: number;
  sort?: string;
}

/** The admin console's whole API surface, as returned by createClient. */
export interface ApiClient {
  /** The combined document; rejected relationships are kept when includeRejected. */
  getGraph(includeRejected: boolean): Promise<SchemaGraph>;
  /** Confirm or reject a relationship; null clears the decision. Returns 204. */
  decideRelationship(id: string, status: RelationshipStatus | null): Promise<void>;
  /** Assert a manual relationship between two column ids; returns its relationship id. */
  addManualRelationship(from: string, to: string): Promise<{ id: string }>;
  /** Remove a manual relationship and/or decision; returns 204. */
  removeRelationship(id: string): Promise<void>;
  /** Label an entity or column id, replacing any previous label; returns 204. */
  setLabel(id: string, label: string, description: string | null): Promise<void>;
  /** Remove the label of an id; returns 204. */
  removeLabel(id: string): Promise<void>;
  /** The entity descriptors of one data source. */
  listEntities(source: string): Promise<EntityDescriptor[]>;
  /** One page of rows of one entity. */
  queryEntity(source: string, entity: string, options?: QueryOptions): Promise<DataPage>;
  /** The last report of every configured source; check=true runs fresh checks. */
  getDrift(check: boolean): Promise<DriftReport[]>;
  /** Accept the snapshot the fingerprint names and get the fresh report back. */
  acceptDrift(source: string, fingerprint: string): Promise<DriftReport>;
  /** Move overlay edits from one id to another after a confirmed rename; returns 204. */
  confirmRename(source: string, from: string, to: string): Promise<void>;
  /** Asks the LLM-backed endpoint for a validated dashboard spec. A previous
   * spec turns the question into a follow-up that updates that dashboard. */
  generateDashboard(question: string, previous?: DashboardSpec | null): Promise<DashboardResult>;
  /** Checked summaries for a spec; null when summaries are off (HTTP 404). */
  summarizeDashboard(spec: DashboardSpec): Promise<DashboardSummaries | null>;
  /** Runs one aggregate widget query by its full URL. */
  queryAggregate(url: string): Promise<AggregateResult>;
  /** Plain GET of any API URL, with the parsed JSON out. */
  getJson<T>(url: string): Promise<T>;
}

/** Appends a query string when the params are non-empty, so plain GETs stay bare. */
function withQuery(path: string, params: URLSearchParams): string {
  const query = params.toString();
  return query ? `${path}?${query}` : path;
}

/**
 * The error message to carry: a JSON body's "message" or "error" field when
 * it has one (the API returns {"error": …} everywhere), else the status
 * text, else a generic HTTP label when the body and text are both absent.
 */
async function readErrorMessage(response: Response): Promise<string> {
  let body: unknown = null;
  try {
    body = await response.json();
  } catch {
    body = null;
  }
  return messageFromBody(body, response);
}

/** The message a parsed error body carries, with the status-text fallback. */
function messageFromBody(body: unknown, response: Response): string {
  if (body !== null && typeof body === "object") {
    const fields = body as Record<string, unknown>;
    for (const key of ["message", "error"]) {
      const value = fields[key];
      if (typeof value === "string" && value.length > 0) {
        return value;
      }
    }
  }
  return response.statusText || `HTTP ${response.status}`;
}

/** A dashboard-endpoint failure: the display message plus the error list. */
interface DashboardError {
  message: string;
  errors: readonly string[];
  missingLinks: readonly MissingLink[];
  reason: string | null;
}

/** Reads the optional needs-link payload without trusting its shape. */
function missingLinksFromBody(body: unknown): MissingLink[] {
  if (body === null || typeof body !== "object") {
    return [];
  }
  const raw = (body as Record<string, unknown>).missingLinks;
  if (!Array.isArray(raw)) {
    return [];
  }
  const links: MissingLink[] = [];
  for (const entry of raw) {
    if (entry === null || typeof entry !== "object") {
      continue;
    }
    const fields = entry as Record<string, unknown>;
    if (typeof fields.column !== "string") {
      continue;
    }
    const candidates: MissingLinkCandidate[] = [];
    if (Array.isArray(fields.candidates)) {
      for (const rawCandidate of fields.candidates) {
        if (rawCandidate === null || typeof rawCandidate !== "object") {
          continue;
        }
        const candidate = rawCandidate as Record<string, unknown>;
        if (typeof candidate.id !== "string" || typeof candidate.to !== "string") {
          continue;
        }
        candidates.push({
          id: candidate.id,
          to: candidate.to,
          status: typeof candidate.status === "string" ? candidate.status : "proposed",
          confidence:
            typeof candidate.confidence === "number" && Number.isFinite(candidate.confidence)
              ? candidate.confidence
              : null,
        });
      }
    }
    links.push({
      column: fields.column,
      label: typeof fields.label === "string" ? fields.label : fields.column,
      candidates,
    });
  }
  return links;
}

/**
 * The generate and summary endpoints answer 422 with {"errors": [...]}
 * when the spec could not be used; the message lists every error so the
 * caller can show what went wrong, and the list itself is kept for callers
 * that render the errors one per line. Other failure shapes fall back to the
 * usual body fields and status text, with an empty list.
 */
async function readDashboardError(response: Response): Promise<DashboardError> {
  let body: unknown = null;
  try {
    body = await response.json();
  } catch {
    body = null;
  }
  if (body !== null && typeof body === "object") {
    const fields = body as Record<string, unknown>;
    const reason = typeof fields.reason === "string" && fields.reason.length > 0
      ? fields.reason
      : null;
    const errors = fields.errors;
    if (Array.isArray(errors)) {
      const messages = errors.filter(
        (entry): entry is string => typeof entry === "string" && entry.length > 0,
      );
      if (messages.length > 0) {
        return {
          message: messages.join("; "),
          errors: messages,
          missingLinks: missingLinksFromBody(body),
          reason,
        };
      }
    }
  }
  return {
    message: messageFromBody(body, response),
    errors: [],
    missingLinks: missingLinksFromBody(body),
    reason: body !== null && typeof body === "object"
      && typeof (body as Record<string, unknown>).reason === "string"
      ? (body as Record<string, unknown>).reason as string
      : null,
  };
}

/** The ApiError for a failed dashboard call, carrying its errors list. */
async function dashboardApiError(response: Response): Promise<ApiError> {
  const failure = await readDashboardError(response);
  return new ApiError(
    response.status,
    failure.message,
    failure.errors,
    failure.missingLinks,
    failure.reason,
  );
}

/**
 * Asks for a dashboard: POST /api/dashboards/generate with the question and,
 * for a follow-up, the current spec as previous. Unlike the other calls, 422
 * carries the spec errors list, so its ApiError builds the message from that
 * body before falling back to the shared one, and also carries the errors.
 */
async function postGenerate(
  fetchImpl: FetchImpl,
  question: string,
  previous?: DashboardSpec | null,
): Promise<DashboardResult> {
  const payload: { question: string; previous?: DashboardSpec } = { question };
  if (previous) {
    payload.previous = previous;
  }
  const response = await fetchImpl("/api/dashboards/generate", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  if (!response.ok) {
    throw await dashboardApiError(response);
  }
  return (await response.json()) as DashboardResult;
}

/**
 * Asks for summaries: POST /api/dashboards/summary with the spec. A 404 means
 * the feature is switched off server-side (dashboard-summaries-enabled is
 * false), which is a normal state, not a failure: the promise resolves to
 * null so callers can simply skip showing summaries. Any other non-2xx keeps
 * the usual ApiError behaviour, with the 422 errors list read from the body.
 */
async function postSummaries(
  fetchImpl: FetchImpl,
  spec: DashboardSpec,
): Promise<DashboardSummaries | null> {
  const response = await fetchImpl("/api/dashboards/summary", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ spec }),
  });
  if (response.status === 404) {
    return null;
  }
  if (!response.ok) {
    throw await dashboardApiError(response);
  }
  return (await response.json()) as DashboardSummaries;
}

/** One request: JSON in when a body is given, parsed JSON or undefined out. */
async function request<T>(
  fetchImpl: FetchImpl,
  method: string,
  url: string,
  payload?: unknown,
): Promise<T> {
  const init: RequestInit = { method };
  if (payload !== undefined) {
    init.headers = { "Content-Type": "application/json" };
    init.body = JSON.stringify(payload);
  }
  const response = await fetchImpl(url, init);
  if (!response.ok) {
    throw new ApiError(response.status, await readErrorMessage(response));
  }
  if (response.status === 204) {
    return undefined as T;
  }
  return (await response.json()) as T;
}

/**
 * Creates the client. Pass a fetch implementation in tests; in the browser
 * the global fetch is used.
 */
export function createClient(fetchImpl: FetchImpl = fetch): ApiClient {
  return {
    getGraph(includeRejected) {
      const params = new URLSearchParams({ includeRejected: String(includeRejected) });
      return request<SchemaGraph>(fetchImpl, "GET", withQuery("/api/graph", params));
    },

    decideRelationship(id, status) {
      // status null clears the decision: the body must carry the null, not omit it.
      return request<void>(fetchImpl, "PUT", "/api/graph/overlay/relationships", {
        id,
        status,
      });
    },

    addManualRelationship(from, to) {
      return request<{ id: string }>(fetchImpl, "POST", "/api/graph/overlay/relationships", {
        from,
        to,
      });
    },

    removeRelationship(id) {
      const params = new URLSearchParams({ id });
      return request<void>(
        fetchImpl,
        "DELETE",
        withQuery("/api/graph/overlay/relationships", params),
      );
    },

    setLabel(id, label, description) {
      return request<void>(fetchImpl, "PUT", "/api/graph/overlay/labels", {
        id,
        label,
        description,
      });
    },

    removeLabel(id) {
      const params = new URLSearchParams({ id });
      return request<void>(fetchImpl, "DELETE", withQuery("/api/graph/overlay/labels", params));
    },

    listEntities(source) {
      return request<EntityDescriptor[]>(fetchImpl, "GET", `/api/data/${encodeURIComponent(source)}`);
    },

    queryEntity(source, entity, options = {}) {
      const params = new URLSearchParams();
      if (options.limit !== undefined) {
        params.set("limit", String(options.limit));
      }
      if (options.offset !== undefined) {
        params.set("offset", String(options.offset));
      }
      if (options.sort !== undefined) {
        params.set("sort", options.sort);
      }
      const path = `/api/data/${encodeURIComponent(source)}/${encodeURIComponent(entity)}`;
      return request<DataPage>(fetchImpl, "GET", withQuery(path, params));
    },

    getDrift(check) {
      const params = new URLSearchParams({ check: String(check) });
      return request<DriftReport[]>(fetchImpl, "GET", withQuery("/api/graph/drift", params));
    },

    acceptDrift(source, fingerprint) {
      const path = `/api/graph/drift/${encodeURIComponent(source)}/accept`;
      return request<DriftReport>(fetchImpl, "POST", path, { fingerprint });
    },

    confirmRename(source, from, to) {
      const path = `/api/graph/drift/${encodeURIComponent(source)}/renames`;
      return request<void>(fetchImpl, "POST", path, { from, to });
    },

    generateDashboard(question, previous) {
      return postGenerate(fetchImpl, question, previous);
    },

    summarizeDashboard(spec) {
      return postSummaries(fetchImpl, spec);
    },

    queryAggregate(url) {
      return request<AggregateResult>(fetchImpl, "GET", url);
    },

    getJson: <T>(url: string): Promise<T> => request<T>(fetchImpl, "GET", url),
  };
}
