import type {
  KnowledgeAnswer,
  KnowledgeDocument,
  KnowledgeFreshness,
  KnowledgeProject,
  KnowledgeScope,
  KnowledgeSource,
  KnowledgeSyncRun,
  SourceStatus,
  SyncRunStatus,
  Authority,
} from "./contracts";

export interface KnowledgeState {
  key: "review" | "authoritative" | "observed" | "unknown";
  label: string;
  tone: "warning" | "success" | "neutral";
}

export interface SearchableKnowledgeDocument {
  id: string;
  title: string;
  summary: string;
  tags?: readonly string[];
  bodyMarkdown: string;
}

export type KnowledgeSearchMatchedField =
  | "title"
  | "summary"
  | "tags"
  | "markdown"
  | "retrieval";

export interface KnowledgeDocumentSearchResult<
  Document extends SearchableKnowledgeDocument = KnowledgeDocument,
> {
  document: Document;
  matchedFields: KnowledgeSearchMatchedField[];
  score: number;
}

type KnowledgeDateValue = Date | string | number | null | undefined;

function date(value: KnowledgeDateValue): Date {
  if (value instanceof Date) return new Date(value.getTime());
  return new Date(
    typeof value === "string" || typeof value === "number" ? value : Number.NaN,
  );
}

export function formatKnowledgeDate(
  value: KnowledgeDateValue,
  fallback = "Not recorded",
): string {
  const parsed = date(value);
  return Number.isNaN(parsed.getTime())
    ? fallback
    : new Intl.DateTimeFormat(undefined, { dateStyle: "medium" }).format(parsed);
}

export function formatKnowledgeDateTime(
  value: KnowledgeDateValue,
  fallback = "Not recorded",
): string {
  const parsed = date(value);
  return Number.isNaN(parsed.getTime())
    ? fallback
    : new Intl.DateTimeFormat(undefined, {
        dateStyle: "medium",
        timeStyle: "short",
      }).format(parsed);
}

export function titleCase(value: string | null | undefined): string {
  return String(value || "document")
    .split(/[-_]/u)
    .filter(Boolean)
    .map((part) => `${part.charAt(0).toUpperCase()}${part.slice(1)}`)
    .join(" ");
}

const ACTIVE_SYNC_RUN_STATUSES: ReadonlySet<SyncRunStatus> = new Set([
  "queued",
  "running",
]);
const SYNC_IN_PROGRESS_STATUSES: ReadonlySet<SyncRunStatus | SourceStatus> = new Set([
  "queued",
  "running",
  "syncing",
]);
const UNSUCCESSFUL_SYNC_STATUSES: ReadonlySet<SyncRunStatus> = new Set([
  "failed",
  "cancelled",
]);

const SYNC_FAILURE_MESSAGES: Readonly<Record<string, string>> = {
  "connector.http.authentication":
    "The upstream service rejected the connector credentials. Check the configured secret references, then retry.",
  "connector.http.authorization":
    "The connector account cannot read this source. Review its upstream permissions, then retry.",
  "connector.http.rate_limit":
    "The upstream service rate-limited this sync. Wait a few minutes, then retry.",
  "connector.http.redirect":
    "The upstream service redirected outside the approved endpoint. Verify the configured base URL.",
  "connector.http.client_error":
    "The upstream service rejected the request. Review the source configuration and connector permissions.",
  "connector.http.server_error":
    "The upstream service is temporarily unavailable. Retry after it recovers.",
  "connector.http.protocol_error":
    "The upstream service returned an unsupported HTTP response. Verify the endpoint configuration, then retry.",
  "connector.transport.timeout":
    "The upstream service did not respond before the request timeout. Retry when connectivity is stable.",
  "connector.transport.unavailable":
    "The upstream service could not be reached. Check backend network access, then retry.",
  "connector.response.invalid":
    "The upstream service returned an invalid response. Retry, and inspect operator logs if it continues.",
  worker_timeout:
    "The code indexer timed out. Check indexer health, then retry.",
  worker_launch:
    "The code indexer could not start. Check indexer configuration, then retry.",
  worker_invalid_response:
    "The code indexer returned an invalid response. Check indexer health, then retry.",
  "sync.run.timeout":
    "Synchronization exceeded its maximum runtime and was stopped. Review the source scope, then retry.",
  "sync.cancelled":
    "Synchronization was cancelled before completion. Confirm service health, then retry.",
  "sync.interrupted":
    "Synchronization was interrupted by a service restart. Confirm service health, then retry.",
};

export function isActiveSyncStatus(value: SyncRunStatus): boolean {
  return ACTIVE_SYNC_RUN_STATUSES.has(value);
}

export function isSyncInProgressStatus(value: SyncRunStatus | SourceStatus): boolean {
  return SYNC_IN_PROGRESS_STATUSES.has(value);
}

export function isUnsuccessfulSyncStatus(value: SyncRunStatus): boolean {
  return UNSUCCESSFUL_SYNC_STATUSES.has(value);
}

export function syncFailureMessage(
  { failureCode }: Pick<KnowledgeSyncRun, "failureCode" | "failureStage"> = {},
): string {
  const normalizedCode = String(failureCode || "").toLowerCase();
  return SYNC_FAILURE_MESSAGES[normalizedCode]
    || "Synchronization failed. Inspect operator logs, then retry.";
}

type KnowledgeStateInput =
  | Authority
  | Pick<KnowledgeDocument, "authority" | "freshness">
  | Pick<KnowledgeSource, "authority">;

export function knowledgeState(value: KnowledgeStateInput): KnowledgeState {
  const authority = typeof value === "string" ? value : value.authority;
  const freshnessStatus = typeof value === "object" && "freshness" in value
    ? value.freshness.status
    : undefined;

  if (authority === "needs-review" || freshnessStatus === "stale") {
    return { key: "review", label: "Needs review", tone: "warning" };
  }
  if (authority === "authoritative") {
    return { key: "authoritative", label: "Authoritative", tone: "success" };
  }
  if (authority === "observed") {
    return { key: "observed", label: "Observed", tone: "neutral" };
  }
  return { key: "unknown", label: "Unverified", tone: "neutral" };
}

export function isCuratedKnowledgeDocument(
  document: Pick<KnowledgeDocument, "kind"> | null | undefined,
): boolean {
  return document?.kind !== "code";
}

export function isWorkspaceProject(
  project: Pick<KnowledgeProject, "id"> | null | undefined,
): boolean {
  return project?.id === "all-knowledge";
}

function normalized(value: string): string {
  return String(value ?? "")
    .normalize("NFKD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLocaleLowerCase("en")
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .trim();
}

export function searchDocuments<Document extends SearchableKnowledgeDocument>(
  documents: readonly Document[],
  query: string,
): KnowledgeDocumentSearchResult<Document>[] {
  const terms = normalized(query).split(/\s+/u).filter(Boolean);
  if (terms.length === 0) {
    return documents.slice(0, 7).map((document) => ({
      document,
      matchedFields: [],
      score: 0,
    }));
  }

  return documents
    .map((document) => {
      const fields = {
        title: normalized(document.title),
        summary: normalized(document.summary),
        tags: normalized(document.tags?.join(" ") ?? ""),
        markdown: normalized(document.bodyMarkdown),
      };
      const matchedFields: KnowledgeSearchMatchedField[] = [];
      if (terms.some((term) => fields.title.includes(term))) matchedFields.push("title");
      if (terms.some((term) => fields.summary.includes(term))) matchedFields.push("summary");
      if (terms.some((term) => fields.tags.includes(term))) matchedFields.push("tags");
      if (terms.some((term) => fields.markdown.includes(term))) matchedFields.push("markdown");
      const score = terms.reduce(
        (total, term) =>
          total +
          (fields.title.includes(term) ? 12 : 0) +
          (fields.tags.includes(term) ? 6 : 0) +
          (fields.summary.includes(term) ? 4 : 0) +
          (fields.markdown.includes(term) ? 1 : 0),
        0,
      );
      return { document, matchedFields, score };
    })
    .filter((result) => result.score > 0)
    .sort(
      (left, right) =>
        right.score - left.score || left.document.title.localeCompare(right.document.title),
    );
}

type SerializableKnowledgeDocument = Pick<
  KnowledgeDocument,
  "authority" | "bodyMarkdown" | "id" | "kind" | "sourceLocator" | "summary" | "title"
> & { freshness?: Pick<KnowledgeFreshness, "status"> };

export function serializeDocumentMarkdown(
  document: SerializableKnowledgeDocument,
  related: readonly Pick<KnowledgeDocument, "id" | "title">[] = [],
): string {
  const frontmatter = [
    "---",
    `id: ${document.id}`,
    `kind: ${document.kind}`,
    `authority: ${document.authority}`,
    `freshness: ${document.freshness?.status || "unknown"}`,
    ...(document.sourceLocator ? [`source: ${document.sourceLocator}`] : []),
    "---",
  ];
  const relationships = related.length
    ? [
        "",
        "## Related context",
        "",
        ...related.map((item) => `- ${item.title} (${item.id})`),
      ]
    : [];
  return [
    ...frontmatter,
    "",
    document.bodyMarkdown || `# ${document.title}\n\n${document.summary}`,
    ...relationships,
  ].join("\n");
}

export function serializeAnswerMarkdown(answer: KnowledgeAnswer): string {
  return [
    "---",
    `id: ${answer.id}`,
    `scope: ${answer.scope.type}${answer.scope.id ? `:${answer.scope.id}` : ""}`,
    `detail: ${answer.detail}`,
    `insufficient_evidence: ${answer.insufficientEvidence}`,
    `created_at: ${answer.createdAt}`,
    "---",
    "",
    `# ${answer.question}`,
    "",
    answer.answerMarkdown,
    "",
    "## Citations",
    "",
    ...answer.citations.map(
      (citation) =>
        `${citation.number}. ${citation.title}${citation.locator ? ` — ${citation.locator}` : ""}`,
    ),
  ].join("\n");
}

export type AgentSerializableKnowledge =
  | KnowledgeAnswer
  | {
      document: KnowledgeDocument;
      related: readonly KnowledgeDocument[];
    };

export function serializeAgentJson(value: AgentSerializableKnowledge): string {
  return JSON.stringify(value, null, 2) ?? "null";
}

export function buildKnowledgeScopes(
  projects: readonly Pick<KnowledgeProject, "id" | "name">[],
): KnowledgeScope[] {
  return [
    { type: "workspace", label: "All knowledge" },
    ...projects.map<KnowledgeScope>((project) => ({
      type: "project",
      id: project.id,
      label: project.name,
    })),
  ];
}

export function scopeKey(scope: KnowledgeScope): string {
  return scope.type === "workspace" ? "workspace:all" : `${scope.type}:${scope.id}`;
}
