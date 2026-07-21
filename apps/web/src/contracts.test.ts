import { describe, expect, it } from "vitest";
import {
  KnowledgeContractError,
  normalizeAnswer,
  normalizeBootstrap,
  normalizeCitation,
  normalizeDocument,
  normalizePage,
  normalizePageSummary,
  normalizeSource,
  normalizeSyncRun,
  type KnowledgeCitation,
  type KnowledgeSyncRun,
} from "./contracts";

const canonicalCitation = {
  id: "citation-recovery",
  number: 1,
  title: "Recovery runbook",
  excerpt: "Restart the worker after checking queue depth.",
  locator: "repository/docs/recovery.md#restart",
  documentId: "doc-recovery",
  sourceId: "source-repository",
  authority: "authoritative",
  freshness: { status: "current", label: "Current" },
} satisfies KnowledgeCitation;

const canonicalSyncRun = {
  id: "run-1",
  sourceId: "confluence-acme-eng",
  status: "failed",
  mode: "incremental",
  createdAt: "2026-07-21T08:00:00Z",
  startedAt: "2026-07-21T08:00:01Z",
  finishedAt: "2026-07-21T08:00:02Z",
  documentsSeen: 3,
  chunksWritten: 2,
  warnings: [],
} satisfies KnowledgeSyncRun;

describe("Kotlin API contracts", () => {
  it("projects the canonical camelCase document and answer fields", () => {
    const document = normalizeDocument({
      authority: "authoritative",
      bodyMarkdown: "# Recovery",
      freshness: { status: "current", label: "Current" },
      id: "doc-recovery",
      kind: "markdown",
      relatedIds: ["doc-rollback"],
      sourceId: "source-repository",
      sourceLocator: "repository/docs/recovery.md",
      summary: "Recovery guidance.",
      tags: ["operations"],
      title: "Recovery",
    });
    const answer = normalizeAnswer({
      answerMarkdown: "Use the recovery guide. [1]",
      citations: [canonicalCitation],
      createdAt: "2026-07-18T12:00:00Z",
      followUps: ["How do I verify recovery?"],
      id: "answer-recovery",
      insufficientEvidence: false,
      detail: "detailed",
      question: "How do I recover?",
      scope: { type: "workspace", label: "All knowledge" },
    });

    expect(document).toMatchObject({
      bodyMarkdown: "# Recovery",
      relatedIds: ["doc-rollback"],
      sourceId: "source-repository",
      sourceLocator: "repository/docs/recovery.md",
      title: "Recovery",
    });
    expect(answer).toMatchObject({
      answerMarkdown: "Use the recovery guide. [1]",
      followUps: ["How do I verify recovery?"],
      insufficientEvidence: false,
    });
  });

  it("projects generated page summaries and citation-bearing page views", () => {
    const summary = normalizePageSummary({
      id: "page-recovery",
      title: "Checkout recovery",
      question: "How do we recover checkout?",
      scope: { type: "project", id: "checkout", label: "Checkout" },
      createdAt: "2026-07-19T10:00:00Z",
    });
    const page = normalizePage({
      ...summary,
      bodyMarkdown: "Follow the runbook. [1]",
      insufficientEvidence: false,
      citations: [canonicalCitation],
      confidence: 0.82,
      detail: "page",
      warnings: ["citation_access_rechecked"],
    });

    expect(summary).toMatchObject({
      id: "page-recovery",
      scope: { type: "project", id: "checkout" },
    });
    expect(page).toMatchObject({
      bodyMarkdown: "Follow the runbook. [1]",
      confidence: 0.82,
      insufficientEvidence: false,
      detail: "page",
    });
    const citation = page.citations[0];
    if (!citation) throw new Error("Expected a normalized page citation");
    expect(citation.number).toBe(1);
  });

  it("does not revive payload wrappers, snake_case fields, or legacy names", () => {
    const wrapped = normalizeBootstrap({
      data: {
        workspace: { name: "Wrapped workspace" },
      },
    });
    const document = normalizeDocument({
      id: "legacy-document",
      markdown: "Legacy body",
      name: "Legacy title",
      related_ids: ["legacy-related"],
      source_id: "legacy-source",
    });

    expect(wrapped.workspace.name).toBe("Knowledge workspace");
    expect(document).toMatchObject({
      bodyMarkdown: "",
      relatedIds: [],
      sourceId: "",
      title: "Untitled document 1",
    });
  });

  it("keeps only bounded content-free sync failure classifications", () => {
    const source = normalizeSource({
      id: "confluence-acme-eng",
      lastErrorCode: "connector.http.rate_limit",
      lastErrorStage: "confluence_connector",
    });
    const run = normalizeSyncRun({
      ...canonicalSyncRun,
      failureCode: "connector.transport.timeout",
      failureStage: "confluence_connector",
    });
    const malformed = normalizeSyncRun({
      ...canonicalSyncRun,
      id: "run-2",
      failureCode: "token=upstream-secret",
      failureStage: "x".repeat(200),
    });

    expect(source).toMatchObject({
      lastErrorCode: "connector.http.rate_limit",
      lastErrorStage: "confluence_connector",
    });
    expect(run).toMatchObject({
      failureCode: "connector.transport.timeout",
      failureStage: "confluence_connector",
      status: "failed",
    });
    expect(malformed.failureCode).toBeUndefined();
    expect(malformed.failureStage).toBeUndefined();
  });

  it("rejects citations and sync runs without authoritative identities", () => {
    const invalidCitations = [
      { field: "citations[0].id", value: { ...canonicalCitation, id: " " } },
      {
        field: "citations[0].locator",
        value: { ...canonicalCitation, locator: "" },
      },
      {
        field: "citations[0].documentId",
        value: { ...canonicalCitation, documentId: "" },
      },
      {
        field: "citations[0].sourceId",
        value: { ...canonicalCitation, sourceId: "" },
      },
    ];
    for (const invalid of invalidCitations) {
      expect(() => normalizeCitation(invalid.value)).toThrow(KnowledgeContractError);
      expect(() => normalizeCitation(invalid.value)).toThrow(invalid.field);
    }

    const invalidRuns = [
      { field: "syncRun.id", value: { ...canonicalSyncRun, id: "" } },
      {
        field: "syncRun.sourceId",
        value: { ...canonicalSyncRun, sourceId: " " },
      },
      {
        field: "syncRun.createdAt",
        value: { ...canonicalSyncRun, createdAt: "" },
      },
    ];
    for (const invalid of invalidRuns) {
      expect(() => normalizeSyncRun(invalid.value)).toThrow(KnowledgeContractError);
      expect(() => normalizeSyncRun(invalid.value)).toThrow(invalid.field);
    }
  });

  it("preserves the supported-or-insufficient evidence invariant", () => {
    const supported = normalizeAnswer({
      id: "answer-supported",
      question: "How do we recover?",
      answerMarkdown: "Use the runbook. [1]",
      insufficientEvidence: false,
      scope: { type: "workspace", label: "All knowledge" },
      citations: [canonicalCitation],
      followUps: [],
      createdAt: "2026-07-21T08:00:00Z",
      confidence: 0.9,
      warnings: [],
      detail: "balanced",
    });
    expect(supported.insufficientEvidence).toBe(false);
    expect(supported.citations).toHaveLength(1);

    const emptyClaim = normalizeAnswer({
      insufficientEvidence: false,
      citations: [],
    });
    expect(emptyClaim).toMatchObject({
      insufficientEvidence: true,
      citations: [],
    });

    const explicitAbstention = normalizeAnswer({
      insufficientEvidence: true,
      citations: [{ id: "untrusted-claim" }],
    });
    expect(explicitAbstention).toMatchObject({
      insufficientEvidence: true,
      citations: [],
    });

    const emptyPage = normalizePage({
      id: "page-empty",
      title: "Empty page",
      question: "What supports this?",
      bodyMarkdown: "No supported answer.",
      scope: { type: "workspace", label: "All knowledge" },
      citations: [],
      createdAt: "2026-07-21T08:00:00Z",
      insufficientEvidence: false,
    });
    expect(emptyPage).toMatchObject({
      insufficientEvidence: true,
      citations: [],
    });
  });
});
