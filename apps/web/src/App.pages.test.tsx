// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { KnowledgeApiClient } from "./api-client";
import type { KnowledgeClient } from "./api-client";
import { normalizeBootstrap, normalizePage } from "./contracts";
import type { KnowledgeScope } from "./contracts";

const scope: KnowledgeScope = { type: "workspace", label: "All knowledge" };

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

function bootstrap() {
  return normalizeBootstrap({
    workspace: { id: "workspace", name: "Company knowledge" },
    documents: [],
    recentDocuments: [],
    projects: [],
    sources: [],
    suggestedQuestions: [],
    stats: {},
    runtime: {
      mode: "live",
      principalContextRevision: "context-a",
      sourceManagement: "denied",
    },
  });
}

function createdPage(question: string) {
  return normalizePage({
    id: "page-private",
    title: "Reusable recovery guide",
    question,
    bodyMarkdown: "Use the approved recovery procedure. [1]",
    insufficientEvidence: false,
    scope,
    citations: [
      {
        id: "citation-1",
        number: 1,
        title: "Recovery procedure",
        excerpt: "Use the approved recovery procedure.",
        documentId: "document-1",
        locator: "support/recovery.md",
        sourceId: "source-repository",
        authority: "authoritative",
        freshness: { status: "current", label: "Current" },
      },
    ],
    createdAt: "2026-07-19T10:00:00Z",
    confidence: 0.9,
    warnings: [],
    detail: "page",
  });
}

describe("App page creation", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(matchMedia);
    window.scrollTo = vi.fn();
    window.history.replaceState({}, "", "/pages/new");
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

  it("posts a private prompt once, then opens the durable page by id", async () => {
    const question = "Turn the confidential recovery process into a reusable guide";
    const page = createdPage(question);
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      createPage: vi.fn(async () => page),
      getPage: vi.fn(async () => page),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
    } satisfies Partial<KnowledgeClient>);
    const replaceState = vi.spyOn(window.history, "replaceState");

    await act(async () => {
      root.render(<App client={client} initialBootstrap={bootstrap()} />);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    const textarea = container.querySelector<HTMLTextAreaElement>(
      'textarea[aria-label="Page question"]',
    );
    if (!textarea) throw new Error("Expected the page question textarea.");
    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      )?.set;
      if (!setValue) throw new Error("Expected the textarea value setter.");
      setValue.call(textarea, question);
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
      const form = textarea.closest("form");
      if (!form) throw new Error("Expected the page creation form.");
      form.dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
      await new Promise((resolve) => setTimeout(resolve, 0));
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.createPage).toHaveBeenCalledWith(
      { question, scope, detail: "page" },
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(replaceState).toHaveBeenCalledWith({}, "", "/pages/page-private");
    expect(replaceState.mock.calls.flat().join(" ")).not.toContain("confidential");
    expect(client.getPage).toHaveBeenCalledWith(
      "page-private",
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(container.querySelector('[data-testid="page-reader"]')).not.toBeNull();
  });

  it("keeps the creation form open when evidence is insufficient", async () => {
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      createPage: vi.fn(async () => {
        throw new Error("The available evidence was not strong enough to create a page");
      }),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => {
      root.render(<App client={client} initialBootstrap={bootstrap()} />);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    const textarea = container.querySelector<HTMLTextAreaElement>(
      'textarea[aria-label="Page question"]',
    );
    if (!textarea) throw new Error("Expected the page question textarea.");
    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      )?.set;
      if (!setValue) throw new Error("Expected the textarea value setter.");
      setValue.call(textarea, "Explain an unsupported process");
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
      const form = textarea.closest("form");
      if (!form) throw new Error("Expected the page creation form.");
      form.dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(window.location.pathname).toBe("/pages/new");
    expect(container.textContent).toContain("This page was not created");
    expect(container.textContent).toContain("not strong enough");
  });
});
