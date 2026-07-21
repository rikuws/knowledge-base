import {
  normalizeAnswer,
  normalizeBootstrap,
  normalizeDocument,
  normalizeDocumentKind,
  normalizePage,
  normalizePageSummary,
  normalizeProject,
  normalizeSource,
  normalizeSyncRun,
  KnowledgeContractError,
  type KnowledgeAnswer,
  type KnowledgeBootstrap,
  type KnowledgeDocument,
  type KnowledgePage,
  type KnowledgePageSummary,
  type KnowledgeProject,
  type KnowledgeScope,
  type KnowledgeSource,
  type KnowledgeSyncRun,
  type DocumentKind,
  type RuntimeMode,
  type ScopedKnowledgeScopeType,
} from "./contracts";
import type { AnswerDetail } from "./answer-detail";
import type {
  KnowledgeDocumentSearchResult,
  KnowledgeSearchMatchedField,
} from "./knowledge-utils";
import { LocalKnowledgeClient } from "./local-knowledge-client";
import type {
  ConfluenceSourceRequest,
  JiraSourceRequest,
  RepositorySourceRequest,
  SlackSourceRequest,
  SourceAccessRequest,
} from "./source-connection";

export interface KnowledgeFetchResponse {
  ok: boolean;
  status: number;
  json(): Promise<unknown>;
}

export type FetchImplementation = (
  url: string,
  options: RequestInit,
) => Promise<KnowledgeFetchResponse>;

export interface RequestOptions {
  signal?: AbortSignal;
}

export interface KnowledgeRequestOptions extends RequestOptions {
  body?: KnowledgeRequestBody;
  method?: KnowledgeHttpMethod;
}

export type KnowledgeHttpMethod = "GET" | "POST";
export type KnowledgeClientMode = RuntimeMode;

export interface KnowledgeApiClientOptions {
  baseUrl?: string;
  fetchImpl?: FetchImplementation;
  fallbackFactory?: (
    options: FallbackKnowledgeClientFactoryOptions,
  ) => Promise<FallbackKnowledgeClient>;
}

export interface FallbackKnowledgeClientFactoryOptions {
  fetchImpl: FetchImplementation;
}

interface BaseDocumentListFilters {
  q?: string;
  kind?: DocumentKind;
  limit?: number;
  offset?: number;
}

type DocumentListScopeFilters =
  | { scopeType?: never; scopeId?: never }
  | { scopeType: "workspace"; scopeId?: never }
  | { scopeType: ScopedKnowledgeScopeType; scopeId: string };

export type DocumentListFilters = BaseDocumentListFilters & DocumentListScopeFilters;

export interface DocumentListResponse {
  items: KnowledgeDocument[];
  total: number;
}

export interface DocumentDetailResponse {
  document: KnowledgeDocument;
  related: KnowledgeDocument[];
}

export interface ProjectListResponse {
  items: KnowledgeProject[];
  total: number;
}

export interface PageListResponse {
  items: KnowledgePageSummary[];
  total: number;
}

export interface AskRequest {
  question: string;
  scope: KnowledgeScope;
  detail?: AnswerDetail;
}

export interface SearchFilters {
  projectIds?: string[];
  sourceIds?: string[];
  documentIds?: string[];
  documentKinds?: SearchDocumentKind[];
  tags?: string[];
  languages?: string[];
  modifiedAfter?: string;
  modifiedBefore?: string;
}

export type SearchMode = "HYBRID" | "LEXICAL" | "SEMANTIC";
export type SearchDocumentKind =
  | "MARKDOWN"
  | "CODE"
  | "PLAIN_TEXT"
  | "CONVERSATION"
  | "ISSUE"
  | "PAGE"
  | "OTHER";

export interface SearchRequest {
  query: string;
  filters?: SearchFilters;
  mode?: SearchMode;
  limit?: number;
  candidateLimit?: number;
  includeNeighborContext?: boolean;
  neighborRadius?: number;
}

export interface SearchScoreBreakdown {
  lexical: number;
  semantic: number;
  reciprocalRankFusion: number;
  recency: number;
  authority: number;
  reranker: number;
  final: number;
}

export interface SearchHitMetadata {
  documentKind: DocumentKind;
}

export interface SearchHit {
  chunkId: string;
  documentId: string;
  sourceId: string;
  projectIds: string[];
  title: string;
  excerpt: string;
  contextualText: string;
  headingPath: string[];
  url?: string;
  ordinal: number;
  lineStart?: number;
  lineEnd?: number;
  scores: SearchScoreBreakdown;
  neighboringChunkIds: string[];
  metadata: SearchHitMetadata;
}

export interface KnowledgeSearchResult extends KnowledgeDocumentSearchResult {
  matchedFields: KnowledgeSearchMatchedField[];
  hit: SearchHit;
}

export interface SearchResponse {
  query: string;
  hits: SearchHit[];
  results: KnowledgeSearchResult[];
  totalCandidates: number;
  tookMillis: number;
  generatedAt: string;
  warnings: string[];
}

export interface SourceSyncResponse {
  source: KnowledgeSource;
  syncRun: KnowledgeSyncRun;
}

export interface MultiSourceSyncResponse {
  sources: SourceSyncResponse[];
}

export type FeedbackRating = "helpful" | "not_helpful";

export interface FeedbackRequest {
  rating: FeedbackRating;
  note?: string;
}

export interface FeedbackReceipt {
  accepted: true;
  feedback: FeedbackRequest;
}

export interface FallbackKnowledgeClient {
  readonly mode: "local-fallback";
  bootstrap(options?: RequestOptions): Promise<KnowledgeBootstrap>;
  listDocuments(
    filters?: DocumentListFilters,
    options?: RequestOptions,
  ): Promise<DocumentListResponse>;
  getDocument(id: string, options?: RequestOptions): Promise<DocumentDetailResponse>;
  listProjects(options?: RequestOptions): Promise<Pick<ProjectListResponse, "items">>;
  getProject(id: string, options?: RequestOptions): Promise<KnowledgeProject>;
  ask(request: AskRequest, options?: RequestOptions): Promise<KnowledgeAnswer>;
  search(request: SearchRequest, options?: RequestOptions): Promise<SearchResponse>;
  getAnswer(id: string, options?: RequestOptions): Promise<KnowledgeAnswer>;
  listPages(options?: RequestOptions): Promise<Pick<PageListResponse, "items">>;
  createPage(request: AskRequest, options?: RequestOptions): Promise<KnowledgePage>;
  getPage(id: string, options?: RequestOptions): Promise<KnowledgePage>;
  sendFeedback(
    id: string,
    feedback: FeedbackRequest,
    options?: RequestOptions,
  ): Promise<FeedbackReceipt>;
  syncSource(id: string, options?: RequestOptions): Promise<SourceSyncResponse>;
}

export interface KnowledgeClient {
  mode: KnowledgeClientMode;
  bootstrap(options?: RequestOptions): Promise<KnowledgeBootstrap>;
  refreshBootstrap(options?: RequestOptions): Promise<KnowledgeBootstrap>;
  listDocuments(
    filters?: DocumentListFilters,
    options?: RequestOptions,
  ): Promise<DocumentListResponse>;
  getDocument(id: string, options?: RequestOptions): Promise<DocumentDetailResponse>;
  listProjects(options?: RequestOptions): Promise<ProjectListResponse>;
  getProject(id: string, options?: RequestOptions): Promise<KnowledgeProject>;
  ask(request: AskRequest, options?: RequestOptions): Promise<KnowledgeAnswer>;
  search(request: SearchRequest, options?: RequestOptions): Promise<SearchResponse>;
  getAnswer(id: string, options?: RequestOptions): Promise<KnowledgeAnswer>;
  listPages(options?: RequestOptions): Promise<PageListResponse>;
  createPage(request: AskRequest, options?: RequestOptions): Promise<KnowledgePage>;
  getPage(id: string, options?: RequestOptions): Promise<KnowledgePage>;
  sendFeedback(
    id: string,
    feedback: FeedbackRequest,
    options?: RequestOptions,
  ): Promise<void>;
  syncSource(id: string, options?: RequestOptions): Promise<SourceSyncResponse>;
  getSyncRun(id: string, options?: RequestOptions): Promise<KnowledgeSyncRun>;
  createRepositorySource(
    source: RepositorySourceRequest,
    options?: RequestOptions,
  ): Promise<SourceSyncResponse>;
  createSlackSources(
    source: SlackSourceRequest,
    options?: RequestOptions,
  ): Promise<MultiSourceSyncResponse>;
  createConfluenceSources(
    source: ConfluenceSourceRequest,
    options?: RequestOptions,
  ): Promise<MultiSourceSyncResponse>;
  createJiraSources(
    source: JiraSourceRequest,
    options?: RequestOptions,
  ): Promise<MultiSourceSyncResponse>;
  updateSourceAccess(
    id: string,
    access: SourceAccessRequest,
    options?: RequestOptions,
  ): Promise<KnowledgeSource>;
}

type KnowledgeRequestBody =
  | AskRequest
  | SearchRequest
  | FeedbackRequest
  | RepositorySourceRequest
  | SlackSourceRequest
  | ConfluenceSourceRequest
  | JiraSourceRequest
  | SourceAccessRequest;

export interface KnowledgeApiErrorOptions {
  status?: number;
  cause?: unknown;
}

export class KnowledgeApiError extends Error {
  readonly status: number | undefined;

  constructor(message: string, { status, cause }: KnowledgeApiErrorOptions = {}) {
    super(message, { cause });
    this.name = "KnowledgeApiError";
    this.status = status;
  }
}

type JsonObject = Readonly<Record<string, unknown>>;

function isJsonObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function record(value: unknown): JsonObject {
  return isJsonObject(value) ? value : {};
}

function text(value: unknown, fallback = ""): string {
  return typeof value === "string" && value.trim() ? value.trim() : fallback;
}

function strings(value: unknown): string[] {
  return Array.isArray(value)
    ? value.filter((item): item is string => typeof item === "string")
    : [];
}

function finiteNumber(value: unknown, fallback = 0): number {
  return typeof value === "number" && Number.isFinite(value) ? value : fallback;
}

function optionalFiniteNumber(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function errorName(value: unknown): string | undefined {
  const candidate = record(value);
  return typeof candidate["name"] === "string" ? candidate["name"] : undefined;
}

function errorText(value: unknown): string {
  const candidate = record(value);
  return typeof candidate["message"] === "string"
    ? candidate["message"]
    : "The knowledge service could not be reached.";
}

function endpoint(baseUrl: string, path: string): string {
  return `${baseUrl.replace(/\/$/u, "")}/${path.replace(/^\//u, "")}`;
}

type QueryValue = string | number | undefined;

function queryString(values: Readonly<Record<string, QueryValue>>): string {
  const query = new URLSearchParams();
  for (const [key, value] of Object.entries(values)) {
    if (value !== undefined && value !== null && value !== "") {
      query.set(key, String(value));
    }
  }
  const serialized = query.toString();
  return serialized ? `?${serialized}` : "";
}

function normalizeScores(value: unknown): SearchScoreBreakdown {
  const candidate = record(value);
  return {
    lexical: finiteNumber(candidate["lexical"]),
    semantic: finiteNumber(candidate["semantic"]),
    reciprocalRankFusion: finiteNumber(candidate["reciprocalRankFusion"]),
    recency: finiteNumber(candidate["recency"]),
    authority: finiteNumber(candidate["authority"]),
    reranker: finiteNumber(candidate["reranker"]),
    final: finiteNumber(candidate["final"]),
  };
}

function normalizeSearchHit(value: unknown, index: number): SearchHit {
  const candidate = record(value);
  const metadata = record(candidate["metadata"]);
  const url = text(candidate["url"]);
  const lineStart = optionalFiniteNumber(candidate["lineStart"]);
  const lineEnd = optionalFiniteNumber(candidate["lineEnd"]);
  return {
    chunkId: text(candidate["chunkId"], `chunk-${index + 1}`),
    documentId: text(candidate["documentId"], `document-${index + 1}`),
    sourceId: text(candidate["sourceId"]),
    projectIds: strings(candidate["projectIds"]),
    title: text(candidate["title"], `Search result ${index + 1}`),
    excerpt: text(candidate["excerpt"]),
    contextualText: text(candidate["contextualText"]),
    headingPath: strings(candidate["headingPath"]),
    ...(url ? { url } : {}),
    ordinal: finiteNumber(candidate["ordinal"], index),
    ...(lineStart === undefined ? {} : { lineStart }),
    ...(lineEnd === undefined ? {} : { lineEnd }),
    scores: normalizeScores(candidate["scores"]),
    neighboringChunkIds: strings(candidate["neighboringChunkIds"]),
    metadata: {
      documentKind: normalizeDocumentKind(metadata["documentKind"]),
    },
  };
}

function normalizeSourceSyncResponse(
  value: unknown,
  expectedSourceId?: string,
): SourceSyncResponse {
  const candidate = record(value);
  const sourceCandidate = record(candidate["source"]);
  const sourceId = text(sourceCandidate["id"]);
  if (!sourceId) throw new KnowledgeContractError("sourceSync.source.id");
  const source = normalizeSource(sourceCandidate);
  if (expectedSourceId !== undefined && sourceId !== expectedSourceId) {
    throw new KnowledgeContractError(
      "sourceSync.source.id",
      "must match the requested source identity",
    );
  }
  const syncRun = normalizeSyncRun(candidate["syncRun"]);
  if (syncRun.sourceId !== sourceId) {
    throw new KnowledgeContractError(
      "sourceSync.syncRun.sourceId",
      "must match source.id",
    );
  }
  return {
    source,
    syncRun,
  };
}

function normalizeMultiSourceSyncResponse(value: unknown): MultiSourceSyncResponse {
  const candidate = record(value);
  if (!Array.isArray(candidate["sources"])) {
    throw new KnowledgeContractError("sourceSync.sources", "must be an array");
  }
  const sources = candidate["sources"];
  return {
    sources: sources.map((source) => normalizeSourceSyncResponse(source)),
  };
}

async function errorMessage(
  response: KnowledgeFetchResponse,
): Promise<string | undefined> {
  try {
    const body = record(await response.json());
    return text(body["message"]) || text(body["error"]) || undefined;
  } catch {
    return undefined;
  }
}

export class KnowledgeApiClient implements KnowledgeClient {
  readonly baseUrl: string;
  readonly fetchImpl: FetchImplementation;
  readonly fallbackFactory: NonNullable<KnowledgeApiClientOptions["fallbackFactory"]>;
  mode: KnowledgeClientMode;
  private fallback: FallbackKnowledgeClient | null;

  constructor({
    baseUrl = "/api",
    fetchImpl = globalThis.fetch,
    fallbackFactory = (options) => LocalKnowledgeClient.create(options),
  }: KnowledgeApiClientOptions = {}) {
    this.baseUrl = baseUrl;
    this.fetchImpl = fetchImpl;
    this.fallbackFactory = fallbackFactory;
    this.mode = "unknown";
    this.fallback = null;
  }

  private async request(
    path: string,
    { body, method = "GET", signal }: KnowledgeRequestOptions = {},
  ): Promise<unknown> {
    if (typeof this.fetchImpl !== "function") {
      throw new KnowledgeApiError("The browser fetch API is unavailable.");
    }
    let response: KnowledgeFetchResponse;
    try {
      // Native Window.fetch is a Web API function, not an object method. Calling
      // it as `this.fetchImpl(...)` gives it the client as its receiver and
      // Chromium rejects that with "Illegal invocation" before any request is
      // dispatched. Detach the configured function before invoking it.
      const fetchRequest = this.fetchImpl;
      response = await fetchRequest(endpoint(this.baseUrl, path), {
        credentials: "same-origin",
        method,
        ...(method === "GET" ? { cache: "no-store" } : {}),
        ...(body !== undefined
          ? { headers: { "Content-Type": "application/json" } }
          : {}),
        ...(signal ? { signal } : {}),
        ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
      });
    } catch (cause) {
      if (errorName(cause) === "AbortError") throw cause;
      throw new KnowledgeApiError("The knowledge service could not be reached.", {
        cause,
      });
    }
    if (!response.ok) {
      const detail = await errorMessage(response);
      throw new KnowledgeApiError(
        detail || `The knowledge service returned HTTP ${response.status}.`,
        { status: response.status },
      );
    }
    if (response.status === 204) return {};
    return response.json();
  }

  async bootstrap({ signal }: RequestOptions = {}): Promise<KnowledgeBootstrap> {
    try {
      return await this.refreshBootstrap(signal ? { signal } : {});
    } catch (error: unknown) {
      if (errorName(error) === "AbortError") throw error;
      this.fallback = await this.fallbackFactory({ fetchImpl: this.fetchImpl });
      this.mode = "local-fallback";
      const value = await this.fallback.bootstrap(signal ? { signal } : {});
      return {
        ...value,
        runtime: {
          ...value.runtime,
          mode: "local-fallback",
          warning: `${errorText(error)} ${value.runtime.warning || ""}`.trim(),
        },
      };
    }
  }

  async refreshBootstrap(
    { signal }: RequestOptions = {},
  ): Promise<KnowledgeBootstrap> {
    const value = normalizeBootstrap(
      await this.request("/bootstrap", signal ? { signal } : {}),
    );
    this.mode = "live";
    const runtime = { ...value.runtime };
    delete runtime.warning;
    return {
      ...value,
      runtime: { ...runtime, mode: "live" },
    };
  }

  private active(): FallbackKnowledgeClient | null {
    if (this.mode === "local-fallback" && this.fallback) return this.fallback;
    return null;
  }

  async listDocuments(
    filters: DocumentListFilters = {},
    options: RequestOptions = {},
  ): Promise<DocumentListResponse> {
    const fallback = this.active();
    if (fallback) return fallback.listDocuments(filters, options);
    const payload = record(await this.request(
      `/documents${queryString({
        q: filters.q,
        kind: filters.kind,
        scopeType: filters.scopeType,
        scopeId: filters.scopeId,
        limit: filters.limit,
        offset: filters.offset,
      })}`,
      options,
    ));
    const items = Array.isArray(payload["items"]) ? payload["items"] : [];
    return {
      items: items.map(normalizeDocument),
      total: finiteNumber(payload["total"], items.length),
    };
  }

  async getDocument(
    id: string,
    options: RequestOptions = {},
  ): Promise<DocumentDetailResponse> {
    const fallback = this.active();
    if (fallback) return fallback.getDocument(id, options);
    const payload = record(
      await this.request(`/documents/${encodeURIComponent(id)}`, options),
    );
    const document = normalizeDocument(payload["document"]);
    const related = Array.isArray(payload["related"])
      ? payload["related"].map(normalizeDocument)
      : [];
    return { document, related };
  }

  async listProjects(
    options: RequestOptions = {},
  ): Promise<ProjectListResponse> {
    const fallback = this.active();
    if (fallback) {
      const response = await fallback.listProjects(options);
      return { ...response, total: response.items.length };
    }
    const payload = record(await this.request("/projects", options));
    const items = Array.isArray(payload["items"]) ? payload["items"] : [];
    return {
      items: items.map(normalizeProject),
      total: finiteNumber(payload["total"], items.length),
    };
  }

  async getProject(
    id: string,
    options: RequestOptions = {},
  ): Promise<KnowledgeProject> {
    const fallback = this.active();
    if (fallback) return fallback.getProject(id, options);
    return normalizeProject(
      await this.request(`/projects/${encodeURIComponent(id)}`, options),
    );
  }

  async ask(
    request: AskRequest,
    options: RequestOptions = {},
  ): Promise<KnowledgeAnswer> {
    const fallback = this.active();
    if (fallback) return fallback.ask(request, options);
    return normalizeAnswer(
      await this.request("/ask", { ...options, body: request, method: "POST" }),
    );
  }

  async search(
    request: SearchRequest,
    options: RequestOptions = {},
  ): Promise<SearchResponse> {
    const fallback = this.active();
    if (fallback) return fallback.search(request, options);
    const payload = record(await this.request("/search", {
      ...options,
      body: request,
      method: "POST",
    }));
    const hits = Array.isArray(payload["hits"])
      ? payload["hits"].map(normalizeSearchHit)
      : [];
    return {
      query: text(payload["query"], request.query),
      hits,
      results: hits.map((hit, index) => {
        return {
          document: normalizeDocument(
            {
              id: hit.documentId,
              title: hit.title,
              kind: hit.metadata.documentKind,
              summary: hit.excerpt,
              bodyMarkdown: hit.contextualText || hit.excerpt,
              sourceId: hit.sourceId,
              sourceLocator: hit.url,
            },
            index,
          ),
          matchedFields: ["retrieval"] satisfies KnowledgeSearchMatchedField[],
          score: hit.scores.final,
          hit,
        };
      }),
      totalCandidates: finiteNumber(payload["totalCandidates"], hits.length),
      tookMillis: finiteNumber(payload["tookMillis"]),
      generatedAt: text(payload["generatedAt"]),
      warnings: strings(payload["warnings"]),
    };
  }

  async getAnswer(
    id: string,
    options: RequestOptions = {},
  ): Promise<KnowledgeAnswer> {
    const fallback = this.active();
    if (fallback) return fallback.getAnswer(id, options);
    return normalizeAnswer(
      await this.request(`/answers/${encodeURIComponent(id)}`, options),
    );
  }

  async listPages(options: RequestOptions = {}): Promise<PageListResponse> {
    const fallback = this.active();
    if (fallback) {
      const response = await fallback.listPages(options);
      return { ...response, total: response.items.length };
    }
    const payload = record(await this.request("/pages", options));
    const items = Array.isArray(payload["items"]) ? payload["items"] : [];
    return {
      items: items.map(normalizePageSummary),
      total: finiteNumber(payload["total"], items.length),
    };
  }

  async createPage(
    request: AskRequest,
    options: RequestOptions = {},
  ): Promise<KnowledgePage> {
    const fallback = this.active();
    if (fallback) return fallback.createPage(request, options);
    return normalizePage(
      await this.request("/pages", { ...options, body: request, method: "POST" }),
    );
  }

  async getPage(
    id: string,
    options: RequestOptions = {},
  ): Promise<KnowledgePage> {
    const fallback = this.active();
    if (fallback) return fallback.getPage(id, options);
    return normalizePage(
      await this.request(`/pages/${encodeURIComponent(id)}`, options),
    );
  }

  async sendFeedback(
    id: string,
    feedback: FeedbackRequest,
    options: RequestOptions = {},
  ): Promise<void> {
    const fallback = this.active();
    if (fallback) {
      await fallback.sendFeedback(id, feedback, options);
      return;
    }
    await this.request(`/answers/${encodeURIComponent(id)}/feedback`, {
      ...options,
      body: feedback,
      method: "POST",
    });
  }

  async syncSource(
    id: string,
    options: RequestOptions = {},
  ): Promise<SourceSyncResponse> {
    const fallback = this.active();
    if (fallback) return fallback.syncSource(id, options);
    const payload = await this.request(`/sources/${encodeURIComponent(id)}/sync`, {
      ...options,
      method: "POST",
    });
    return normalizeSourceSyncResponse(payload, id);
  }

  async getSyncRun(
    id: string,
    options: RequestOptions = {},
  ): Promise<KnowledgeSyncRun> {
    this.requireLiveSourceManagement();
    const syncRun = normalizeSyncRun(
      await this.request(`/sync-runs/${encodeURIComponent(id)}`, options),
    );
    if (syncRun.id !== id) {
      throw new KnowledgeContractError(
        "syncRun.id",
        "must match the requested sync run identity",
      );
    }
    return syncRun;
  }

  async createRepositorySource(
    source: RepositorySourceRequest,
    options: RequestOptions = {},
  ): Promise<SourceSyncResponse> {
    this.requireLiveSourceManagement();
    return normalizeSourceSyncResponse(
      await this.request("/sources/repository", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createSlackSources(
    source: SlackSourceRequest,
    options: RequestOptions = {},
  ): Promise<MultiSourceSyncResponse> {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/slack", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createConfluenceSources(
    source: ConfluenceSourceRequest,
    options: RequestOptions = {},
  ): Promise<MultiSourceSyncResponse> {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/confluence", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createJiraSources(
    source: JiraSourceRequest,
    options: RequestOptions = {},
  ): Promise<MultiSourceSyncResponse> {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/jira", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async updateSourceAccess(
    id: string,
    access: SourceAccessRequest,
    options: RequestOptions = {},
  ): Promise<KnowledgeSource> {
    this.requireLiveSourceManagement();
    return normalizeSource(
      await this.request(`/sources/${encodeURIComponent(id)}/access`, {
        ...options,
        body: access,
        method: "POST",
      }),
    );
  }

  private requireLiveSourceManagement(): void {
    if (this.active()) {
      throw new KnowledgeApiError(
        "Source management requires the retrieval API. Offline mode is read-only.",
      );
    }
  }
}

export const knowledgeApi = new KnowledgeApiClient();
