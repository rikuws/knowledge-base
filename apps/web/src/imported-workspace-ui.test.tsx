import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { App } from "./App";
import { FINTRAFFIC_BRAND } from "./branding";
import { DocumentPage } from "./components/DocumentPage";
import { normalizeBootstrap } from "./contracts";
import {
  createOfflineBootstrap,
  LocalKnowledgeClient,
} from "./local-knowledge-client";

const checkedAt = "2026-07-10T10:00:00.000Z";

function retrievalBootstrap() {
  return normalizeBootstrap({
    workspace: {
      generatedAt: checkedAt,
      id: "workspace-acme",
      name: "Acme engineering",
      description: "Permission-aware engineering knowledge.",
      productName: "Knowledge",
    },
    documents: [
      {
        authority: "authoritative",
        bodyMarkdown: [
          "# Payments API",
          "",
          "## Purpose",
          "",
          "Process **customer payments**.",
          "",
          "- Authorize",
          "- Settle",
        ].join("\n"),
        freshness: { status: "current", checkedAt },
        id: "doc-payments-overview",
        kind: "markdown",
        owner: { id: "owner-payments", name: "Payments engineering" },
        relatedIds: ["doc-payments-incident"],
        sourceId: "source-payments",
        sourceLocator: "payments/docs/overview.md",
        summary: "Processes customer payments.",
        tags: ["payments"],
        title: "Payments API",
        updatedAt: checkedAt,
      },
      {
        authority: "authoritative",
        bodyMarkdown: "# Incident response\n\nUse exponential backoff for gateway timeouts.",
        freshness: { status: "current", checkedAt },
        id: "doc-payments-incident",
        kind: "markdown",
        owner: { id: "owner-payments", name: "Payments engineering" },
        relatedIds: ["doc-payments-overview"],
        sourceId: "source-payments",
        sourceLocator: "payments/support/incident.md",
        summary: "Diagnose gateway timeouts and known payment incidents.",
        tags: ["support"],
        title: "Payments incident response",
        updatedAt: checkedAt,
      },
    ],
    recentDocuments: [],
    featuredDocuments: [],
    projects: [],
    sources: [
      {
        authority: "authoritative",
        description: "Canonical Markdown from the payments repository.",
        documentCount: 2,
        health: "healthy",
        id: "source-payments",
        kind: "repository",
        lastSyncAt: checkedAt,
        name: "Payments repository",
        permission: "Repository access inherited",
        status: "healthy",
      },
    ],
    suggestedQuestions: ["How should gateway timeouts be handled?"],
    stats: {
      authoritativeCount: 2,
      documentCount: 2,
      projectCount: 0,
      reviewCount: 0,
      sourceCount: 1,
    },
    runtime: { mode: "live" },
  });
}

describe("retrieval workspace UI", () => {
  it("renders an API-backed, question-first home without fictional sample data", () => {
    const markup = renderToStaticMarkup(
      <App initialBootstrap={retrievalBootstrap()} />,
    );

    expect(markup).toContain("Acme engineering");
    expect(markup).toContain("<strong>FinTraffic</strong>");
    expect(markup).toContain('src="/fintraffic-mark.svg"');
    expect(markup).toContain("Ask with evidence");
    expect(markup).toContain("Ask what your team knows.");
    expect(markup).toContain("Sources cited");
    expect(markup).toContain("No generated pages yet");
    expect(markup).toContain("Create page");
    expect(markup).not.toContain("Explore knowledge");
    expect(markup).not.toContain("Payments API");
    expect(markup).not.toContain("Local evidence mode");
  });

  it("accepts a deployment brand without replacing the API workspace identity", () => {
    const markup = renderToStaticMarkup(
      <App
        brand={{
          ...FINTRAFFIC_BRAND,
          title: "Acme Search",
          logoSrc: "/acme-mark.svg",
          showWorkspaceName: true,
        }}
        initialBootstrap={retrievalBootstrap()}
      />,
    );

    expect(markup).toContain("<strong>Acme Search</strong>");
    expect(markup).toContain('src="/acme-mark.svg"');
    expect(markup).toContain("<small>Acme engineering</small>");
  });

  it("keeps canonical Markdown, owner, and source evidence on document pages", () => {
    const bootstrap = retrievalBootstrap();
    const document = bootstrap.documents[0];
    const relatedDocument = bootstrap.documents[1];
    const source = bootstrap.sources[0];
    if (!document || !relatedDocument || !source) {
      throw new Error("Expected the retrieval bootstrap evidence.");
    }
    const related = [relatedDocument];
    const markup = renderToStaticMarkup(
      <DocumentPage
        answerDetail="balanced"
        document={document}
        onAsk={() => {}}
        onAnswerDetailChange={() => {}}
        onBack={() => {}}
        onOpenDocument={() => {}}
        onOpenSourceLocator={() => {}}
        onOpenSources={() => {}}
        onScopeChange={() => {}}
        related={related}
        scope={{ type: "document", id: document.id, label: document.title }}
        scopes={[{ type: "document", id: document.id, label: document.title }]}
        source={source}
      />,
    );

    expect(markup).toContain("Payments API");
    expect(markup).toContain("Payments engineering");
    expect(markup).toContain("payments/docs/overview.md");
    expect(markup).toContain("Process <strong>customer payments</strong>.");
    expect(markup).toContain("<ul><li>Authorize</li><li>Settle</li></ul>");
    expect(markup).not.toContain("/visuals/archive/");
    expect(markup).toContain("Payments incident response");
    expect(markup).toContain("Searching Payments API");
    expect(markup).not.toContain('aria-label="Knowledge scope"');
  });

  it("uses an honest zero-document fallback when the API is unavailable", () => {
    const bootstrap = createOfflineBootstrap("Service unavailable.");

    expect(bootstrap.documents).toEqual([]);
    expect(bootstrap.projects).toEqual([]);
    expect(bootstrap.sources).toEqual([]);
    expect(bootstrap.stats.documentCount).toBe(0);
    expect(bootstrap.runtime.warning).toBe("Service unavailable.");
  });

  it("offline questions abstain without loading sample or model knowledge", async () => {
    const client = new LocalKnowledgeClient(createOfflineBootstrap());
    const answer = await client.ask({
      question: "How should gateway timeouts be handled?",
      scope: { type: "workspace", label: "All knowledge" },
      detail: "balanced",
    });

    expect(answer.insufficientEvidence).toBe(true);
    expect(answer.citations).toEqual([]);
    expect(answer.answerMarkdown).toContain("Knowledge service unavailable");
    expect(answer.answerMarkdown).toContain("has not loaded sample data");
    await expect(client.getAnswer(answer.id)).resolves.toEqual(answer);
  });
});
