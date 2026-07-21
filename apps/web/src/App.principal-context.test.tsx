// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { KnowledgeApiClient } from "./api-client";
import type { KnowledgeClient } from "./api-client";
import { normalizeBootstrap } from "./contracts";
import type { KnowledgeDocument } from "./contracts";

function matchMedia(query: string): MediaQueryList {
  return {
    matches: true,
    media: query,
    onchange: null,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    dispatchEvent: vi.fn(() => true),
  };
}

function knowledgeDocument(id: string, title: string, bodyMarkdown: string): KnowledgeDocument {
  return {
    authority: "authoritative",
    bodyMarkdown,
    freshness: { status: "current", label: "Current" },
    id,
    kind: "markdown",
    relatedIds: [],
    sourceId: "source-1",
    sourceLocator: `repo://source-1/${id}.md`,
    summary: `${title} summary`,
    tags: [],
    title,
  };
}

function bootstrap(revision: string, documents: KnowledgeDocument[]) {
  return normalizeBootstrap({
    workspace: { id: "workspace", name: "Company knowledge" },
    documents,
    recentDocuments: documents,
    featuredDocuments: documents,
    projects: [],
    sources: [
      {
        id: "source-1",
        kind: "repository",
        name: "Product repository",
        status: "healthy",
      },
    ],
    suggestedQuestions: [],
    stats: {},
    runtime: {
      mode: "live",
      principalContextRevision: revision,
      sourceManagement: "denied",
    },
  });
}

describe("App principal context revalidation", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(matchMedia);
    window.scrollTo = vi.fn();
    window.history.replaceState({}, "", "/documents/old-doc");
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    window.history.replaceState({}, "", "/");
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  it("clears old principal evidence and returns home when the opaque revision changes", async () => {
    const oldDocument = knowledgeDocument(
      "old-doc",
      "Previous principal runbook",
      "Sensitive old body",
    );
    const newDocument = knowledgeDocument(
      "new-doc",
      "New principal runbook",
      "Current body",
    );
    const initial = bootstrap("context-a", [oldDocument]);
    const refreshed = bootstrap("context-b", [newDocument]);
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      getDocument: vi.fn(async () => ({ document: oldDocument, related: [] })),
      listDocuments: vi.fn(async () => ({
        items: refreshed.documents,
        total: refreshed.documents.length,
      })),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
      listProjects: vi.fn(async () => ({ items: [], total: 0 })),
      refreshBootstrap: vi.fn(async () => refreshed),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => {
      root.render(<App client={client} initialBootstrap={initial} />);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });
    expect(container.textContent).toContain("Sensitive old body");

    await act(async () => {
      window.dispatchEvent(new Event("focus"));
      await new Promise((resolve) => setTimeout(resolve, 0));
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.refreshBootstrap).toHaveBeenCalledOnce();
    expect(window.location.pathname).toBe("/");
    expect(container.textContent).not.toContain("Previous principal runbook");
    expect(container.textContent).not.toContain("Sensitive old body");

    const browseButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent === "Browse",
    );
    if (!browseButton) throw new Error("Expected the Browse button.");
    await act(async () => browseButton.click());
    expect(container.textContent).toContain("New principal runbook");
  });
});
