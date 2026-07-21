import { describe, expect, it } from "vitest";
import type { KnowledgeAnswer } from "./contracts";
import {
  buildKnowledgeScopes,
  formatKnowledgeDate,
  knowledgeState,
  isActiveSyncStatus,
  isCuratedKnowledgeDocument,
  isSyncInProgressStatus,
  isUnsuccessfulSyncStatus,
  scopeKey,
  searchDocuments,
  serializeAnswerMarkdown,
  serializeDocumentMarkdown,
  syncFailureMessage,
  titleCase,
} from "./knowledge-utils";

describe("source synchronization display helpers", () => {
  it("keeps queued, running, and source-level syncing states active", () => {
    expect(isActiveSyncStatus("queued")).toBe(true);
    expect(isActiveSyncStatus("running")).toBe(true);
    expect(isActiveSyncStatus("succeeded")).toBe(false);
    expect(isSyncInProgressStatus("queued")).toBe(true);
    expect(isSyncInProgressStatus("running")).toBe(true);
    expect(isSyncInProgressStatus("syncing")).toBe(true);
    expect(isSyncInProgressStatus("degraded")).toBe(false);
    expect(isUnsuccessfulSyncStatus("failed")).toBe(true);
    expect(isUnsuccessfulSyncStatus("cancelled")).toBe(true);
    expect(isUnsuccessfulSyncStatus("succeeded")).toBe(false);
  });

  it("maps allowlisted failure codes without echoing unknown details", () => {
    expect(syncFailureMessage({ failureCode: "connector.http.rate_limit" }))
      .toContain("rate-limited");
    expect(syncFailureMessage({ failureCode: "sync.run.timeout" }))
      .toContain("maximum runtime");

    const unknown = syncFailureMessage({
      failureCode: "secret-token-from-upstream",
      failureStage: "upstream payload",
    });
    expect(unknown).toBe("Synchronization failed. Inspect operator logs, then retry.");
    expect(unknown).not.toContain("secret-token-from-upstream");
  });
});

describe("knowledge transformations", () => {
  it("searches normalized display fields with stable ranking", () => {
    const documents = [
      { id: "secondary", title: "Recovery notes", summary: "Payments", tags: [], bodyMarkdown: "" },
      { id: "primary", title: "Payments rollback", summary: "Recovery", tags: ["runbook"], bodyMarkdown: "" },
    ];

    expect(searchDocuments(documents, "payments rollback").map(({ document }) => document.id))
      .toEqual(["primary", "secondary"]);
    expect(searchDocuments(documents, "")).toHaveLength(2);
    expect(searchDocuments(documents, "missing")).toEqual([]);
  });

  it("serializes provenance without changing scope identity", () => {
    const document: Parameters<typeof serializeDocumentMarkdown>[0] = {
      id: "rollback",
      kind: "markdown",
      authority: "authoritative",
      freshness: { status: "current" },
      sourceLocator: "payments/rollback.md",
      title: "Rollback",
      summary: "Recover safely.",
      bodyMarkdown: "# Rollback\n\nRecover safely.",
    };
    const answer = {
      id: "answer",
      question: "How do we recover?",
      answerMarkdown: "Use the runbook.",
      scope: { type: "project", id: "payments", label: "Payments" },
      detail: "balanced",
      insufficientEvidence: false,
      createdAt: "2026-07-21T08:00:00Z",
      citations: [{
        id: "citation-1",
        number: 1,
        title: "Rollback",
        excerpt: "Recover safely.",
        locator: "payments/rollback.md",
        documentId: "rollback",
        sourceId: "payments-repository",
        authority: "authoritative",
        freshness: { status: "current", label: "Current" },
      }],
      followUps: [],
      confidence: 0.95,
      warnings: [],
    } satisfies KnowledgeAnswer;

    expect(serializeDocumentMarkdown(document)).toContain("source: payments/rollback.md");
    expect(serializeAnswerMarkdown(answer)).toContain("scope: project:payments");
    expect(scopeKey(answer.scope)).toBe("project:payments");
    expect(buildKnowledgeScopes([{ id: "payments", name: "Payments" }])).toEqual([
      { type: "workspace", label: "All knowledge" },
      { type: "project", id: "payments", label: "Payments" },
    ]);
  });

  it("keeps authority, dates, and document kinds explicit", () => {
    expect(knowledgeState({ authority: "needs-review" }).tone).toBe("warning");
    expect(knowledgeState("authoritative").tone).toBe("success");
    expect(knowledgeState("observed").key).toBe("observed");
    expect(knowledgeState("unknown").key).toBe("unknown");
    expect(isCuratedKnowledgeDocument({ kind: "markdown" })).toBe(true);
    expect(isCuratedKnowledgeDocument({ kind: "code" })).toBe(false);
    expect(formatKnowledgeDate("not-a-date", "Unknown")).toBe("Unknown");
    expect(titleCase("needs_review")).toBe("Needs Review");
  });
});
