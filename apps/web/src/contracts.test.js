import { describe, expect, it } from "vitest";
import {
  normalizeAnswer,
  normalizeBootstrap,
  normalizeDocument,
  normalizePage,
  normalizePageSummary,
  normalizeSource,
  normalizeSyncRun,
} from "./contracts.js";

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
      citations: [],
      createdAt: "2026-07-18T12:00:00Z",
      followUps: ["How do I verify recovery?"],
      detail: "detailed",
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
      citations: [{ id: "citation-1", title: "Runbook" }],
      confidence: 0.82,
      detail: "brief",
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
      detail: "brief",
    });
    expect(page.citations[0].number).toBe(1);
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
      sourceId: undefined,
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
      id: "run-1",
      sourceId: source.id,
      status: "FAILED",
      failureCode: "connector.transport.timeout",
      failureStage: "confluence_connector",
    });
    const malformed = normalizeSyncRun({
      id: "run-2",
      sourceId: source.id,
      status: "failed",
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
});
