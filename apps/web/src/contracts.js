/**
 * Browser projections of the Kotlin API's canonical camelCase contracts.
 *
 * These normalizers add safe display defaults, but deliberately do not accept
 * legacy payload wrappers, snake_case fields, or former platform aliases.
 */

import { normalizeAnswerDetail } from "./answer-detail.js";

/**
 * @typedef {"authoritative" | "observed" | "needs-review" | "unknown"} Authority
 */

/**
 * @typedef {object} KnowledgeScope
 * @property {"workspace" | "project" | "source" | "document"} type
 * @property {string=} id
 * @property {string} label
 */

/**
 * @typedef {object} KnowledgeDocument
 * @property {string} id
 * @property {string} title
 * @property {string} kind
 * @property {string} summary
 * @property {string} bodyMarkdown
 * @property {Authority} authority
 * @property {{status: string, checkedAt?: string, reviewAfter?: string, updatedAt?: string, label: string}} freshness
 * @property {string=} sourceId
 * @property {string=} sourceLocator
 * @property {{id?: string, name: string}=} owner
 * @property {readonly string[]} tags
 * @property {readonly string[]} relatedIds
 */

/**
 * @typedef {object} KnowledgeCitation
 * @property {string} id
 * @property {number} number
 * @property {string} title
 * @property {string} excerpt
 * @property {string=} locator
 * @property {string=} documentId
 * @property {string=} sourceId
 * @property {Authority} authority
 * @property {{status: string, label: string, checkedAt?: string}=} freshness
 * @property {string=} url
 */

/**
 * @typedef {object} KnowledgeAnswer
 * @property {string} id
 * @property {string} question
 * @property {string} answerMarkdown
 * @property {boolean} insufficientEvidence
 * @property {KnowledgeScope} scope
 * @property {readonly KnowledgeCitation[]} citations
 * @property {readonly string[]} followUps
 * @property {string} createdAt
 * @property {"brief" | "balanced" | "detailed"} detail
 */

/**
 * A durable presentation of one grounded answer. Pages are not source evidence
 * and are never folded back into retrieval.
 *
 * @typedef {object} KnowledgePageSummary
 * @property {string} id
 * @property {string} title
 * @property {string} question
 * @property {KnowledgeScope} scope
 * @property {string} createdAt
 */

/**
 * @typedef {KnowledgePageSummary & object} KnowledgePage
 * @property {string} bodyMarkdown
 * @property {boolean} insufficientEvidence
 * @property {readonly KnowledgeCitation[]} citations
 * @property {number} confidence
 * @property {readonly string[]} warnings
 * @property {"brief" | "balanced" | "detailed"} detail
 */

/**
 * @typedef {object} KnowledgeProject
 * @property {string} id
 * @property {string} name
 * @property {string} summary
 * @property {string} status
 * @property {string=} ownerName
 * @property {string=} targetDate
 * @property {readonly string[]} documentIds
 * @property {readonly string[]} sourceIds
 * @property {readonly KnowledgeDocument[]} documents
 */

/**
 * @typedef {object} KnowledgeSource
 * @property {string} id
 * @property {string} name
 * @property {string} kind
 * @property {string} description
 * @property {string} status
 * @property {string} health
 * @property {string} permission
 * @property {number} documentCount
 * @property {string=} lastSyncAt
 * @property {string=} lastError
 * @property {string=} lastErrorStage
 * @property {string=} lastErrorCode
 * @property {Authority} authority
 */

/**
 * @typedef {object} KnowledgeSyncRun
 * @property {string} id
 * @property {string} sourceId
 * @property {string} status
 * @property {string=} failureStage
 * @property {string=} failureCode
 */

const AUTHORITIES = new Set([
  "authoritative",
  "observed",
  "needs-review",
  "unknown",
]);

function record(value) {
  return value && typeof value === "object" && !Array.isArray(value)
    ? value
    : {};
}

function string(value, fallback = "") {
  return typeof value === "string" && value.trim() ? value.trim() : fallback;
}

function strings(value) {
  return Array.isArray(value)
    ? value.filter((item) => typeof item === "string" && item.trim())
    : [];
}

function number(value, fallback = 0) {
  const candidate = Number(value);
  return Number.isFinite(candidate) ? candidate : fallback;
}

function syncClassification(value) {
  const candidate = string(value).toLowerCase();
  return /^[a-z_][a-z0-9_.]{0,127}$/u.test(candidate) ? candidate : undefined;
}

export function normalizeAuthority(value) {
  const normalized = string(value, "unknown").toLowerCase();
  return AUTHORITIES.has(normalized) ? normalized : "unknown";
}

export function normalizeFreshness(value, updatedAt) {
  const candidate = record(value);
  const checkedAt = string(candidate.checkedAt);
  const reviewAfter = string(candidate.reviewAfter);
  const explicitStatus = string(candidate.status).toLowerCase();
  let status = explicitStatus || "unknown";

  if (!explicitStatus && reviewAfter) {
    const dueAt = new Date(reviewAfter).getTime();
    if (!Number.isNaN(dueAt)) status = dueAt < Date.now() ? "stale" : "current";
  } else if (!explicitStatus && (checkedAt || updatedAt)) {
    status = "current";
  }

  const label =
    string(candidate.label) ||
    ({ current: "Current", stale: "Review due", unknown: "Not recorded" }[
      status
    ] ?? `${status.charAt(0).toUpperCase()}${status.slice(1)}`);

  return {
    status,
    label,
    ...(checkedAt ? { checkedAt } : {}),
    ...(reviewAfter ? { reviewAfter } : {}),
    ...(updatedAt ? { updatedAt } : {}),
  };
}

/** @returns {KnowledgeDocument} */
export function normalizeDocument(value, index = 0) {
  const candidate = record(value);
  const updatedAt = string(candidate.updatedAt || candidate.freshness?.checkedAt);
  const ownerValue = record(candidate.owner);
  const ownerName = string(ownerValue.name);

  return {
    id: string(candidate.id, `document-${index + 1}`),
    title: string(candidate.title, `Untitled document ${index + 1}`),
    kind: string(candidate.kind, "other"),
    summary: string(candidate.summary, "No summary has been recorded."),
    bodyMarkdown: string(candidate.bodyMarkdown),
    authority: normalizeAuthority(candidate.authority),
    freshness: normalizeFreshness(candidate.freshness, updatedAt),
    sourceId: string(candidate.sourceId) || undefined,
    sourceLocator: string(candidate.sourceLocator) || undefined,
    owner: ownerName
      ? { ...(string(ownerValue.id) ? { id: string(ownerValue.id) } : {}), name: ownerName }
      : undefined,
    tags: strings(candidate.tags),
    relatedIds: strings(candidate.relatedIds),
    updatedAt: updatedAt || undefined,
  };
}

/** @returns {KnowledgeSource} */
export function normalizeSource(value, index = 0) {
  const candidate = record(value);
  const health = string(candidate.health, "unknown").toLowerCase();
  return {
    id: string(candidate.id, `source-${index + 1}`),
    name: string(candidate.name, `Source ${index + 1}`),
    kind: string(candidate.kind, "repository"),
    description: string(candidate.description, "Connected knowledge source."),
    status: string(candidate.status, health),
    health,
    permission: string(candidate.permission, "Source permissions enforced"),
    documentCount: number(candidate.documentCount),
    lastSyncAt: string(candidate.lastSyncAt) || undefined,
    lastError: string(candidate.lastError) || undefined,
    lastErrorStage: syncClassification(candidate.lastErrorStage),
    lastErrorCode: syncClassification(candidate.lastErrorCode),
    authority: normalizeAuthority(candidate.authority),
  };
}

/** @returns {KnowledgeSyncRun} */
export function normalizeSyncRun(value) {
  const candidate = record(value);
  const normalized = {
    ...candidate,
    id: string(candidate.id),
    sourceId: string(candidate.sourceId),
    status: string(candidate.status, "unknown").toLowerCase(),
  };
  const failureStage = syncClassification(candidate.failureStage);
  const failureCode = syncClassification(candidate.failureCode);
  if (failureStage) normalized.failureStage = failureStage;
  else delete normalized.failureStage;
  if (failureCode) normalized.failureCode = failureCode;
  else delete normalized.failureCode;
  return normalized;
}

/** @returns {KnowledgeProject} */
export function normalizeProject(value, index = 0) {
  const candidate = record(value);
  return {
    id: string(candidate.id, `project-${index + 1}`),
    name: string(candidate.name, `Project ${index + 1}`),
    summary: string(candidate.summary, "No project summary has been recorded."),
    status: string(candidate.status, "active"),
    ownerName: string(candidate.ownerName) || undefined,
    targetDate: string(candidate.targetDate) || undefined,
    documentIds: strings(candidate.documentIds),
    sourceIds: strings(candidate.sourceIds),
    documents: Array.isArray(candidate.documents)
      ? candidate.documents.map(normalizeDocument)
      : [],
  };
}

export function normalizeScope(value) {
  const candidate = record(value);
  const type = ["workspace", "project", "source", "document"].includes(candidate.type)
    ? candidate.type
    : "workspace";
  return {
    type,
    ...(string(candidate.id) ? { id: string(candidate.id) } : {}),
    label: string(candidate.label, type === "workspace" ? "All knowledge" : "Selected knowledge"),
  };
}

/** @returns {KnowledgeCitation} */
export function normalizeCitation(value, index = 0) {
  const candidate = record(value);
  return {
    id: string(candidate.id, `citation-${index + 1}`),
    number: number(candidate.number, index + 1),
    title: string(candidate.title, `Evidence ${index + 1}`),
    excerpt: string(candidate.excerpt, "No excerpt was returned."),
    locator: string(candidate.locator) || undefined,
    documentId: string(candidate.documentId) || undefined,
    sourceId: string(candidate.sourceId) || undefined,
    authority: normalizeAuthority(candidate.authority),
    freshness: candidate.freshness
      ? normalizeFreshness(candidate.freshness)
      : undefined,
    url: string(candidate.url) || undefined,
  };
}

/** @returns {KnowledgeAnswer} */
export function normalizeAnswer(value) {
  const candidate = record(value);
  const citations = Array.isArray(candidate.citations)
    ? candidate.citations.map(normalizeCitation)
    : [];
  return {
    id: string(candidate.id, `answer-${Date.now()}`),
    question: string(candidate.question, "Untitled question"),
    answerMarkdown: string(candidate.answerMarkdown),
    insufficientEvidence: Boolean(candidate.insufficientEvidence),
    scope: normalizeScope(candidate.scope),
    citations,
    followUps: strings(candidate.followUps),
    createdAt: string(candidate.createdAt, new Date().toISOString()),
    confidence: number(candidate.confidence),
    warnings: strings(candidate.warnings),
    detail: normalizeAnswerDetail(candidate.detail),
  };
}

/** @returns {KnowledgePageSummary} */
export function normalizePageSummary(value, index = 0) {
  const candidate = record(value);
  const question = string(candidate.question, "Untitled page");
  return {
    id: string(candidate.id, `page-${index + 1}`),
    title: string(candidate.title, question),
    question,
    scope: normalizeScope(candidate.scope),
    createdAt: string(candidate.createdAt, new Date().toISOString()),
  };
}

/** @returns {KnowledgePage} */
export function normalizePage(value) {
  const candidate = record(value);
  const summary = normalizePageSummary(candidate);
  const citations = Array.isArray(candidate.citations)
    ? candidate.citations.map(normalizeCitation)
    : [];
  return {
    ...summary,
    bodyMarkdown: string(candidate.bodyMarkdown),
    insufficientEvidence: Boolean(candidate.insufficientEvidence),
    citations,
    confidence: number(candidate.confidence),
    warnings: strings(candidate.warnings),
    detail: normalizeAnswerDetail(candidate.detail),
  };
}

export function normalizeBootstrap(value) {
  const candidate = record(value);
  const workspace = record(candidate.workspace);
  const documents = Array.isArray(candidate.documents)
    ? candidate.documents.map(normalizeDocument)
    : [];
  const recentDocuments = Array.isArray(candidate.recentDocuments)
    ? candidate.recentDocuments.map(normalizeDocument)
    : documents.slice(0, 5);
  const projects = Array.isArray(candidate.projects)
    ? candidate.projects.map(normalizeProject)
    : [];
  const sources = Array.isArray(candidate.sources)
    ? candidate.sources.map(normalizeSource)
    : [];
  const statsValue = record(candidate.stats);
  return {
    workspace: {
      id: string(workspace.id, "knowledge-workspace"),
      name: string(workspace.name, "Knowledge workspace"),
      description: string(
        workspace.description,
        "Permission-aware answers grounded in organizational evidence.",
      ),
      generatedAt: string(workspace.generatedAt),
      productName: string(workspace.productName, "Knowledge"),
    },
    stats: {
      documentCount: number(statsValue.documentCount, documents.length),
      sourceCount: number(statsValue.sourceCount, sources.length),
      projectCount: number(statsValue.projectCount, projects.length),
      authoritativeCount: number(statsValue.authoritativeCount),
      reviewCount: number(statsValue.reviewCount),
    },
    documents,
    recentDocuments,
    featuredDocuments: Array.isArray(candidate.featuredDocuments)
      ? candidate.featuredDocuments.map(normalizeDocument)
      : recentDocuments,
    projects,
    sources,
    suggestedQuestions: strings(candidate.suggestedQuestions),
    runtime: record(candidate.runtime),
  };
}
