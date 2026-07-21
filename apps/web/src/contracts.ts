/**
 * Browser projections of the Kotlin API's canonical camelCase contracts.
 *
 * Every exported model is closed. Network values remain `unknown` until these
 * normalizers project only the fields the UI is allowed to consume.
 */

import { normalizeAnswerDetail, type AnswerDetail } from "./answer-detail";

type JsonObject = Readonly<Record<string, unknown>>;

export type Authority =
  | "authoritative"
  | "observed"
  | "needs-review"
  | "unknown";
export type FreshnessStatus = "current" | "stale" | "unknown";
export type DocumentKind =
  | "markdown"
  | "code"
  | "plain-text"
  | "conversation"
  | "issue"
  | "page"
  | "other";
export type ProjectStatus = "active" | "unknown";
export type SourceKind =
  | "repository"
  | "slack"
  | "confluence"
  | "jira"
  | "unknown";
export type SourceStatus =
  | "healthy"
  | "syncing"
  | "paused"
  | "degraded"
  | "disconnected"
  | "unknown";
export type SourceHealth = SourceStatus;
export type SyncRunStatus =
  | "queued"
  | "running"
  | "succeeded"
  | "failed"
  | "cancelled"
  | "unknown";
export type SyncMode = "incremental" | "full" | "live" | "unknown";
export type RuntimeMode = "live" | "local-fallback" | "unknown";
export type SourceManagementMode = "allowed" | "denied";
export type KnowledgeStorageMode = "memory" | "postgres" | "unknown";

export type KnowledgeScopeType = "workspace" | "project" | "source" | "document";
export type ScopedKnowledgeScopeType = Exclude<KnowledgeScopeType, "workspace">;

export interface WorkspaceKnowledgeScope {
  type: "workspace";
  id?: never;
  label: string;
}

export interface ScopedKnowledgeScope {
  type: ScopedKnowledgeScopeType;
  id: string;
  label: string;
}

export type KnowledgeScope = WorkspaceKnowledgeScope | ScopedKnowledgeScope;

export interface KnowledgeFreshness {
  status: FreshnessStatus;
  label: string;
  checkedAt?: string;
  reviewAfter?: string;
  updatedAt?: string;
}

export interface KnowledgeDocument {
  id: string;
  title: string;
  kind: DocumentKind;
  summary: string;
  bodyMarkdown: string;
  authority: Authority;
  freshness: KnowledgeFreshness;
  sourceId: string;
  sourceLocator?: string;
  owner?: { id?: string; name: string };
  tags: string[];
  relatedIds: string[];
  updatedAt?: string;
}

export interface KnowledgeCitation {
  id: string;
  number: number;
  title: string;
  excerpt: string;
  locator: string;
  documentId: string;
  sourceId: string;
  authority: Authority;
  freshness: KnowledgeFreshness;
  url?: string;
}

export type NonEmptyKnowledgeCitations = readonly [
  KnowledgeCitation,
  ...KnowledgeCitation[],
];

export interface InsufficientKnowledgeEvidence {
  readonly insufficientEvidence: true;
  readonly citations: readonly [];
}

export interface SupportedKnowledgeEvidence {
  readonly insufficientEvidence: false;
  readonly citations: NonEmptyKnowledgeCitations;
}

export type KnowledgeEvidence =
  | InsufficientKnowledgeEvidence
  | SupportedKnowledgeEvidence;

export interface KnowledgeAnswerFields {
  id: string;
  question: string;
  answerMarkdown: string;
  scope: KnowledgeScope;
  followUps: string[];
  createdAt: string;
  detail: AnswerDetail;
  confidence: number;
  warnings: string[];
}

export type KnowledgeAnswer = KnowledgeAnswerFields & KnowledgeEvidence;

/** A durable cited presentation that is never folded back into retrieval. */
export interface KnowledgePageSummary {
  id: string;
  title: string;
  question: string;
  scope: KnowledgeScope;
  createdAt: string;
}

export interface KnowledgePageFields extends KnowledgePageSummary {
  bodyMarkdown: string;
  confidence: number;
  warnings: string[];
  detail: AnswerDetail;
}

export type KnowledgePage = KnowledgePageFields & KnowledgeEvidence;

export interface KnowledgeProject {
  id: string;
  name: string;
  summary: string;
  status: ProjectStatus;
  ownerName?: string;
  targetDate?: string;
  documentIds: string[];
  sourceIds: string[];
  documents: KnowledgeDocument[];
}

export interface KnowledgeSource {
  id: string;
  name: string;
  kind: SourceKind;
  description: string;
  status: SourceStatus;
  health: SourceHealth;
  permission: string;
  documentCount: number;
  lastSyncAt?: string;
  lastError?: string;
  lastErrorStage?: string;
  lastErrorCode?: string;
  authority: Authority;
}

export interface KnowledgeSyncRun {
  id: string;
  sourceId: string;
  status: SyncRunStatus;
  mode: SyncMode;
  createdAt: string;
  startedAt?: string | null;
  finishedAt?: string | null;
  documentsSeen: number;
  chunksWritten: number;
  warnings: string[];
  error?: string;
  failureStage?: string;
  failureCode?: string;
}

export interface KnowledgeRuntime {
  mode: RuntimeMode;
  sourceManagement: SourceManagementMode;
  warning?: string;
  principalContextRevision?: string;
  storage?: KnowledgeStorageMode;
  answerSynthesis?: string;
  proseEmbedding?: string;
  proseEmbeddingModel?: string;
  proseEmbeddingGeneration?: string;
  proseEmbeddingRevision?: string;
  proseEmbeddingDimensions?: string;
  proseEmbeddingState?: string;
  codeIndexer?: string;
  codeEmbeddingGeneration?: string;
  codeEmbeddingState?: string;
}

export interface KnowledgeBootstrap {
  workspace: {
    id: string;
    name: string;
    description: string;
    generatedAt: string;
    productName: string;
  };
  stats: {
    documentCount: number;
    sourceCount: number;
    projectCount: number;
    authoritativeCount: number;
    reviewCount: number;
  };
  documents: KnowledgeDocument[];
  recentDocuments: KnowledgeDocument[];
  featuredDocuments: KnowledgeDocument[];
  projects: KnowledgeProject[];
  sources: KnowledgeSource[];
  suggestedQuestions: string[];
  runtime: KnowledgeRuntime;
}

const FRESHNESS_STATUSES: readonly FreshnessStatus[] = ["current", "stale", "unknown"];
const DOCUMENT_KINDS: readonly DocumentKind[] = [
  "markdown",
  "code",
  "plain-text",
  "conversation",
  "issue",
  "page",
  "other",
];
const PROJECT_STATUSES: readonly ProjectStatus[] = ["active", "unknown"];
const SOURCE_KINDS: readonly SourceKind[] = [
  "repository",
  "slack",
  "confluence",
  "jira",
  "unknown",
];
const SOURCE_STATUSES: readonly SourceStatus[] = [
  "healthy",
  "syncing",
  "paused",
  "degraded",
  "disconnected",
  "unknown",
];
const SYNC_RUN_STATUSES: readonly SyncRunStatus[] = [
  "queued",
  "running",
  "succeeded",
  "failed",
  "cancelled",
  "unknown",
];
const SYNC_MODES: readonly SyncMode[] = ["incremental", "full", "live", "unknown"];
const RUNTIME_MODES: readonly RuntimeMode[] = ["live", "local-fallback", "unknown"];
const STORAGE_MODES: readonly KnowledgeStorageMode[] = ["memory", "postgres", "unknown"];

export class KnowledgeContractError extends Error {
  readonly field: string;

  constructor(field: string, requirement = "must be a nonblank string") {
    super(`Invalid knowledge API contract: ${field} ${requirement}.`);
    this.name = "KnowledgeContractError";
    this.field = field;
  }
}

function isJsonObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function record(value: unknown): JsonObject {
  return isJsonObject(value) ? value : {};
}

function text(value: unknown, fallback = ""): string {
  return typeof value === "string" && value.trim() ? value.trim() : fallback;
}

function requiredText(value: unknown, field: string): string {
  const normalized = text(value);
  if (!normalized) throw new KnowledgeContractError(field);
  return normalized;
}

function strings(value: unknown): string[] {
  return Array.isArray(value)
    ? value.filter(
        (item): item is string => typeof item === "string" && Boolean(item.trim()),
      )
    : [];
}

function finiteNumber(value: unknown, fallback = 0): number {
  return typeof value === "number" && Number.isFinite(value) ? value : fallback;
}

function boolean(value: unknown, fallback = false): boolean {
  return typeof value === "boolean" ? value : fallback;
}

function isLiteral<T extends string>(value: unknown, values: readonly T[]): value is T {
  if (typeof value !== "string") return false;
  const stringValues: readonly string[] = values;
  return stringValues.includes(value);
}

function normalizedLiteral<T extends string>(
  value: unknown,
  values: readonly T[],
  fallback: T,
  replaceUnderscores = false,
): T {
  const lowered = text(value).toLocaleLowerCase("en");
  const normalized = replaceUnderscores ? lowered.replaceAll("_", "-") : lowered;
  return isLiteral(normalized, values) ? normalized : fallback;
}

function syncClassification(value: unknown): string | undefined {
  const candidate = text(value).toLowerCase();
  return /^[a-z_][a-z0-9_.]{0,127}$/u.test(candidate) ? candidate : undefined;
}

export function normalizeAuthority(value: unknown): Authority {
  const normalized = text(value, "unknown").toLowerCase();
  if (
    normalized === "authoritative"
    || normalized === "observed"
    || normalized === "needs-review"
  ) {
    return normalized;
  }
  return "unknown";
}

export function normalizeDocumentKind(value: unknown): DocumentKind {
  return normalizedLiteral(value, DOCUMENT_KINDS, "other", true);
}

export function normalizeFreshness(
  value: unknown,
  updatedAt?: string,
): KnowledgeFreshness {
  const candidate = record(value);
  const checkedAt = text(candidate["checkedAt"]);
  const reviewAfter = text(candidate["reviewAfter"]);
  const explicitStatus = normalizedLiteral(
    candidate["status"],
    FRESHNESS_STATUSES,
    "unknown",
  );
  let status = explicitStatus;

  if (explicitStatus === "unknown" && reviewAfter) {
    const dueAt = new Date(reviewAfter).getTime();
    if (!Number.isNaN(dueAt)) status = dueAt < Date.now() ? "stale" : "current";
  } else if (explicitStatus === "unknown" && (checkedAt || updatedAt)) {
    status = "current";
  }

  const defaultLabel = status === "current"
    ? "Current"
    : status === "stale"
      ? "Review due"
      : "Not recorded";

  return {
    status,
    label: text(candidate["label"], defaultLabel),
    ...(checkedAt ? { checkedAt } : {}),
    ...(reviewAfter ? { reviewAfter } : {}),
    ...(updatedAt ? { updatedAt } : {}),
  };
}

export function normalizeDocument(value: unknown, index = 0): KnowledgeDocument {
  const candidate = record(value);
  const freshnessValue = record(candidate["freshness"]);
  const updatedAt = text(candidate["updatedAt"] || freshnessValue["checkedAt"]);
  const ownerValue = record(candidate["owner"]);
  const ownerName = text(ownerValue["name"]);
  const ownerId = text(ownerValue["id"]);

  return {
    id: text(candidate["id"], `document-${index + 1}`),
    title: text(candidate["title"], `Untitled document ${index + 1}`),
    kind: normalizeDocumentKind(candidate["kind"]),
    summary: text(candidate["summary"], "No summary has been recorded."),
    bodyMarkdown: text(candidate["bodyMarkdown"]),
    authority: normalizeAuthority(candidate["authority"]),
    freshness: normalizeFreshness(candidate["freshness"], updatedAt),
    sourceId: text(candidate["sourceId"]),
    ...(text(candidate["sourceLocator"])
      ? { sourceLocator: text(candidate["sourceLocator"]) }
      : {}),
    ...(ownerName
      ? { owner: { ...(ownerId ? { id: ownerId } : {}), name: ownerName } }
      : {}),
    tags: strings(candidate["tags"]),
    relatedIds: strings(candidate["relatedIds"]),
    ...(updatedAt ? { updatedAt } : {}),
  };
}

export function normalizeSource(value: unknown, index = 0): KnowledgeSource {
  const candidate = record(value);
  const health = normalizedLiteral(candidate["health"], SOURCE_STATUSES, "unknown");
  const status = normalizedLiteral(candidate["status"], SOURCE_STATUSES, health);
  const lastSyncAt = text(candidate["lastSyncAt"]);
  const lastError = text(candidate["lastError"]);
  const lastErrorStage = syncClassification(candidate["lastErrorStage"]);
  const lastErrorCode = syncClassification(candidate["lastErrorCode"]);
  return {
    id: text(candidate["id"], `source-${index + 1}`),
    name: text(candidate["name"], `Source ${index + 1}`),
    kind: normalizedLiteral(candidate["kind"], SOURCE_KINDS, "unknown", true),
    description: text(candidate["description"], "Connected knowledge source."),
    status,
    health,
    permission: text(candidate["permission"], "Source permissions enforced"),
    documentCount: finiteNumber(candidate["documentCount"]),
    ...(lastSyncAt ? { lastSyncAt } : {}),
    ...(lastError ? { lastError } : {}),
    ...(lastErrorStage ? { lastErrorStage } : {}),
    ...(lastErrorCode ? { lastErrorCode } : {}),
    authority: normalizeAuthority(candidate["authority"]),
  };
}

export function normalizeSyncRun(value: unknown): KnowledgeSyncRun {
  const candidate = record(value);
  const startedAtValue = candidate["startedAt"];
  const finishedAtValue = candidate["finishedAt"];
  const startedAt = text(startedAtValue);
  const finishedAt = text(finishedAtValue);
  const error = text(candidate["error"]);
  const failureStage = syncClassification(candidate["failureStage"]);
  const failureCode = syncClassification(candidate["failureCode"]);
  return {
    id: requiredText(candidate["id"], "syncRun.id"),
    sourceId: requiredText(candidate["sourceId"], "syncRun.sourceId"),
    status: normalizedLiteral(candidate["status"], SYNC_RUN_STATUSES, "unknown"),
    mode: normalizedLiteral(candidate["mode"], SYNC_MODES, "unknown"),
    createdAt: requiredText(candidate["createdAt"], "syncRun.createdAt"),
    ...(startedAt ? { startedAt } : startedAtValue === null ? { startedAt: null } : {}),
    ...(finishedAt ? { finishedAt } : finishedAtValue === null ? { finishedAt: null } : {}),
    documentsSeen: finiteNumber(candidate["documentsSeen"]),
    chunksWritten: finiteNumber(candidate["chunksWritten"]),
    warnings: strings(candidate["warnings"]),
    ...(error ? { error } : {}),
    ...(failureStage ? { failureStage } : {}),
    ...(failureCode ? { failureCode } : {}),
  };
}

export function normalizeProject(value: unknown, index = 0): KnowledgeProject {
  const candidate = record(value);
  const ownerName = text(candidate["ownerName"]);
  const targetDate = text(candidate["targetDate"]);
  return {
    id: text(candidate["id"], `project-${index + 1}`),
    name: text(candidate["name"], `Project ${index + 1}`),
    summary: text(candidate["summary"], "No project summary has been recorded."),
    status: normalizedLiteral(candidate["status"], PROJECT_STATUSES, "active"),
    ...(ownerName ? { ownerName } : {}),
    ...(targetDate ? { targetDate } : {}),
    documentIds: strings(candidate["documentIds"]),
    sourceIds: strings(candidate["sourceIds"]),
    documents: Array.isArray(candidate["documents"])
      ? candidate["documents"].map(normalizeDocument)
      : [],
  };
}

export function normalizeScope(value: unknown): KnowledgeScope {
  const candidate = record(value);
  const requestedType = text(candidate["type"]);
  const id = text(candidate["id"]);
  if (
    id
    && (
      requestedType === "project"
      || requestedType === "source"
      || requestedType === "document"
    )
  ) {
    return {
      type: requestedType,
      id,
      label: text(candidate["label"], "Selected knowledge"),
    };
  }
  return {
    type: "workspace",
    label: text(candidate["label"], "All knowledge"),
  };
}

export function normalizeCitation(value: unknown, index = 0): KnowledgeCitation {
  const candidate = record(value);
  const url = text(candidate["url"]);
  const field = `citations[${index}]`;
  return {
    id: requiredText(candidate["id"], `${field}.id`),
    number: finiteNumber(candidate["number"], index + 1),
    title: text(candidate["title"], `Evidence ${index + 1}`),
    excerpt: text(candidate["excerpt"], "No excerpt was returned."),
    locator: requiredText(candidate["locator"], `${field}.locator`),
    documentId: requiredText(candidate["documentId"], `${field}.documentId`),
    sourceId: requiredText(candidate["sourceId"], `${field}.sourceId`),
    authority: normalizeAuthority(candidate["authority"]),
    freshness: normalizeFreshness(candidate["freshness"]),
    ...(url ? { url } : {}),
  };
}

function normalizeEvidence(candidate: JsonObject): KnowledgeEvidence {
  if (boolean(candidate["insufficientEvidence"])) {
    return { insufficientEvidence: true, citations: [] };
  }
  const citations = Array.isArray(candidate["citations"])
    ? candidate["citations"].map(normalizeCitation)
    : [];
  const [firstCitation, ...remainingCitations] = citations;
  if (!firstCitation) return { insufficientEvidence: true, citations: [] };
  const nonEmptyCitations: NonEmptyKnowledgeCitations = [
    firstCitation,
    ...remainingCitations,
  ];
  return { insufficientEvidence: false, citations: nonEmptyCitations };
}

export function normalizeAnswer(value: unknown): KnowledgeAnswer {
  const candidate = record(value);
  const evidence = normalizeEvidence(candidate);
  return {
    id: text(candidate["id"], `answer-${Date.now()}`),
    question: text(candidate["question"], "Untitled question"),
    answerMarkdown: text(candidate["answerMarkdown"]),
    scope: normalizeScope(candidate["scope"]),
    followUps: strings(candidate["followUps"]),
    createdAt: text(candidate["createdAt"], new Date().toISOString()),
    confidence: finiteNumber(candidate["confidence"]),
    warnings: strings(candidate["warnings"]),
    detail: normalizeAnswerDetail(candidate["detail"]),
    ...evidence,
  };
}

export function normalizePageSummary(
  value: unknown,
  index = 0,
): KnowledgePageSummary {
  const candidate = record(value);
  const question = text(candidate["question"], "Untitled page");
  return {
    id: text(candidate["id"], `page-${index + 1}`),
    title: text(candidate["title"], question),
    question,
    scope: normalizeScope(candidate["scope"]),
    createdAt: text(candidate["createdAt"], new Date().toISOString()),
  };
}

export function normalizePage(value: unknown): KnowledgePage {
  const candidate = record(value);
  const summary = normalizePageSummary(candidate);
  const evidence = normalizeEvidence(candidate);
  return {
    ...summary,
    bodyMarkdown: text(candidate["bodyMarkdown"]),
    confidence: finiteNumber(candidate["confidence"]),
    warnings: strings(candidate["warnings"]),
    detail: normalizeAnswerDetail(candidate["detail"]),
    ...evidence,
  };
}

function optionalText(candidate: JsonObject, key: string): string | undefined {
  return text(candidate[key]) || undefined;
}

function normalizeRuntime(value: unknown): KnowledgeRuntime {
  const candidate = record(value);
  const warning = optionalText(candidate, "warning");
  const principalContextRevision = optionalText(candidate, "principalContextRevision");
  const storageValue = optionalText(candidate, "storage");
  const storage = storageValue
    ? normalizedLiteral(storageValue, STORAGE_MODES, "unknown")
    : undefined;
  const answerSynthesis = optionalText(candidate, "answerSynthesis");
  const proseEmbedding = optionalText(candidate, "proseEmbedding");
  const proseEmbeddingModel = optionalText(candidate, "proseEmbeddingModel");
  const proseEmbeddingGeneration = optionalText(candidate, "proseEmbeddingGeneration");
  const proseEmbeddingRevision = optionalText(candidate, "proseEmbeddingRevision");
  const proseEmbeddingDimensions = optionalText(candidate, "proseEmbeddingDimensions");
  const proseEmbeddingState = optionalText(candidate, "proseEmbeddingState");
  const codeIndexer = optionalText(candidate, "codeIndexer");
  const codeEmbeddingGeneration = optionalText(candidate, "codeEmbeddingGeneration");
  const codeEmbeddingState = optionalText(candidate, "codeEmbeddingState");
  return {
    mode: normalizedLiteral(candidate["mode"], RUNTIME_MODES, "unknown"),
    sourceManagement: candidate["sourceManagement"] === "allowed" ? "allowed" : "denied",
    ...(warning ? { warning } : {}),
    ...(principalContextRevision ? { principalContextRevision } : {}),
    ...(storage ? { storage } : {}),
    ...(answerSynthesis ? { answerSynthesis } : {}),
    ...(proseEmbedding ? { proseEmbedding } : {}),
    ...(proseEmbeddingModel ? { proseEmbeddingModel } : {}),
    ...(proseEmbeddingGeneration ? { proseEmbeddingGeneration } : {}),
    ...(proseEmbeddingRevision ? { proseEmbeddingRevision } : {}),
    ...(proseEmbeddingDimensions ? { proseEmbeddingDimensions } : {}),
    ...(proseEmbeddingState ? { proseEmbeddingState } : {}),
    ...(codeIndexer ? { codeIndexer } : {}),
    ...(codeEmbeddingGeneration ? { codeEmbeddingGeneration } : {}),
    ...(codeEmbeddingState ? { codeEmbeddingState } : {}),
  };
}

export function normalizeBootstrap(value: unknown): KnowledgeBootstrap {
  const candidate = record(value);
  const workspace = record(candidate["workspace"]);
  const documents = Array.isArray(candidate["documents"])
    ? candidate["documents"].map(normalizeDocument)
    : [];
  const recentDocuments = Array.isArray(candidate["recentDocuments"])
    ? candidate["recentDocuments"].map(normalizeDocument)
    : documents.slice(0, 5);
  const projects = Array.isArray(candidate["projects"])
    ? candidate["projects"].map(normalizeProject)
    : [];
  const sources = Array.isArray(candidate["sources"])
    ? candidate["sources"].map(normalizeSource)
    : [];
  const statsValue = record(candidate["stats"]);
  return {
    workspace: {
      id: text(workspace["id"], "knowledge-workspace"),
      name: text(workspace["name"], "Knowledge workspace"),
      description: text(
        workspace["description"],
        "Permission-aware answers grounded in organizational evidence.",
      ),
      generatedAt: text(workspace["generatedAt"]),
      productName: text(workspace["productName"], "Knowledge"),
    },
    stats: {
      documentCount: finiteNumber(statsValue["documentCount"], documents.length),
      sourceCount: finiteNumber(statsValue["sourceCount"], sources.length),
      projectCount: finiteNumber(statsValue["projectCount"], projects.length),
      authoritativeCount: finiteNumber(statsValue["authoritativeCount"]),
      reviewCount: finiteNumber(statsValue["reviewCount"]),
    },
    documents,
    recentDocuments,
    featuredDocuments: Array.isArray(candidate["featuredDocuments"])
      ? candidate["featuredDocuments"].map(normalizeDocument)
      : recentDocuments,
    projects,
    sources,
    suggestedQuestions: strings(candidate["suggestedQuestions"]),
    runtime: normalizeRuntime(candidate["runtime"]),
  };
}
