import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import type { KnowledgeSource } from "../contracts";
import { normalizeSource } from "../contracts";
import { SourcesPage } from "./SourcesPage";

function knowledgeSource(
  overrides: Omit<Partial<KnowledgeSource>, "authority"> &
    Pick<KnowledgeSource, "id" | "name"> & { authority?: string },
) {
  return normalizeSource({
    authority: "authoritative",
    description: "Canonical evidence.",
    documentCount: 0,
    health: "healthy",
    kind: "repository",
    permission: "Inherited workspace access",
    status: "healthy",
    ...overrides,
  });
}

describe("SourcesPage", () => {
  it("renders source descriptions as safe inline Markdown", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description:
              "Canonical **Markdown** from [payments](https://example.com/payments).",
            id: "source-payments",
            kind: "repository",
            name: "Payments repository",
            health: "healthy",
            status: "healthy",
          }),
        ]}
      />,
    );

    expect(markup).toContain("Canonical <strong>Markdown</strong>");
    expect(markup).toContain(
      '<span class="markdown-link-text">payments</span>',
    );
    expect(markup).not.toContain("<a ");
    expect(markup).not.toContain("**Markdown**");
  });

  it("shows every management control only for an allowed management session", () => {
    const source = knowledgeSource({
      authority: "authoritative",
      description: "Canonical evidence.",
      id: "source-payments",
      kind: "repository",
      name: "Payments repository",
      health: "healthy",
      status: "healthy",
    });
    const denied = renderToStaticMarkup(<SourcesPage sources={[source]} />);
    const allowed = renderToStaticMarkup(
      <SourcesPage canManageSources sources={[source]} />,
    );

    expect(denied).not.toContain("Connect source");
    expect(denied).not.toContain("Set read access");
    expect(denied).not.toContain("Sync now");
    expect(allowed).toContain("Connect source");
    expect(allowed).toContain("Set read access");
    expect(allowed).toContain("Sync now");
  });

  it("renders queued and failed synchronization state honestly", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        canManageSources
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description: "Canonical evidence.",
            id: "source-payments",
            kind: "repository",
            name: "Payments repository",
            health: "healthy",
            status: "healthy",
          }),
          knowledgeSource({
            authority: "community",
            description: "Observed discussion.",
            id: "source-slack",
            kind: "slack",
            name: "Engineering Slack",
            health: "healthy",
            status: "healthy",
          }),
        ]}
        syncState={{
          "source-payments": {
            status: "failed",
            error: "The background synchronization failed.",
          },
          "source-slack": { status: "queued", error: "" },
        }}
      />,
    );

    expect(markup).toContain("Failed");
    expect(markup).toContain("Queued");
    expect(markup).toContain("The background synchronization failed.");
    expect(markup).not.toContain('class="source-state healthy"');
    expect(markup).toContain("0 of 2 sources are healthy");
  });

  it("keeps active and reloaded synchronizations disabled", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        canManageSources
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description: "Canonical evidence.",
            id: "source-queued",
            kind: "confluence",
            name: "Queued source",
            health: "healthy",
            status: "healthy",
          }),
          knowledgeSource({
            authority: "authoritative",
            description: "Canonical evidence.",
            id: "source-reloaded",
            kind: "jira",
            name: "Reloaded source",
            health: "syncing",
            status: "syncing",
          }),
        ]}
        syncState={{
          "source-queued": { status: "queued", runId: "run-queued" },
        }}
      />,
    );

    expect(markup).toContain("Queued");
    expect(markup).toContain("Syncing…");
    expect(markup.match(/disabled=""/gu)).toHaveLength(2);
    expect(markup).not.toContain(">Sync now</button>");
  });

  it("returns a succeeded run to the refreshed source health", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        canManageSources
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description: "Canonical evidence.",
            id: "source-succeeded",
            kind: "confluence",
            name: "Succeeded source",
            health: "healthy",
            status: "healthy",
          }),
        ]}
        syncState={{
          "source-succeeded": { status: "succeeded", runId: "run-succeeded" },
        }}
      />,
    );

    expect(markup).toContain("All 1 sources are healthy");
    expect(markup).toContain(">Healthy</span>");
    expect(markup).toContain(">Sync now</button>");
    expect(markup).not.toContain(">Succeeded</span>");
  });

  it("shows actionable content-free failure guidance", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        canManageSources
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description: "Canonical evidence.",
            id: "source-confluence",
            kind: "confluence",
            name: "Confluence",
            health: "degraded",
            status: "degraded",
            lastError: "upstream-secret-response",
            lastErrorStage: "confluence_connector",
            lastErrorCode: "connector.http.rate_limit",
          }),
        ]}
      />,
    );

    expect(markup).toContain("rate-limited this sync");
    expect(markup).not.toContain("upstream-secret-response");
  });

  it("renders Jira as a distinct connected source type", () => {
    const markup = renderToStaticMarkup(
      <SourcesPage
        sources={[
          knowledgeSource({
            authority: "authoritative",
            description: "Issues from the approved Jira project.",
            id: "source-jira",
            kind: "jira",
            name: "Engineering Jira",
            health: "healthy",
            status: "healthy",
          }),
        ]}
      />,
    );

    expect(markup).toContain('class="source-logo jira"');
    expect(markup).toContain("Engineering Jira");
    expect(markup).toContain("Issues from the approved Jira project.");
  });
});
