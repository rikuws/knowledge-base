// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  normalizePage,
  type KnowledgePage as KnowledgePageModel,
  type KnowledgeScope,
} from "../contracts";
import {
  CreatePagePage,
  KnowledgePage,
  PagesPage,
} from "./PagesPage";

const workspaceScope: KnowledgeScope = { type: "workspace", label: "All knowledge" };

function page(): KnowledgePageModel {
  return normalizePage({
    id: "page-recovery",
    title: "Checkout recovery",
    question: "How do we recover checkout?",
    bodyMarkdown: "Follow the **recovery runbook**. [1]",
    insufficientEvidence: false,
    scope: workspaceScope,
    citations: [
      {
        id: "citation-1",
        number: 1,
        title: "Recovery runbook",
        excerpt: "Follow the approved checkout recovery sequence.",
        locator: "support/recovery.md",
        documentId: "document-recovery",
        sourceId: "source-repository",
        authority: "authoritative",
        freshness: { status: "current", label: "Current" },
      },
    ],
    createdAt: "2026-07-19T10:00:00Z",
    detail: "balanced",
  });
}

describe("generated pages", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  it("renders a durable page list without presenting pages as source evidence", () => {
    const value = page();
    const markup = renderToStaticMarkup(
      <PagesPage
        error=""
        onCreatePage={() => {}}
        onOpenPage={() => {}}
        onRetry={() => {}}
        pages={[value]}
        status="ready"
      />,
    );

    expect(markup).toContain("Checkout recovery");
    expect(markup).toContain("Source evidence remains authoritative");
    expect(markup).toContain('data-testid="page-list"');
    expect(markup).not.toContain("Authoritative</");
  });

  it("submits an ask-like page prompt with the selected scope", async () => {
    const onCreate = vi.fn();
    await act(async () =>
      root.render(
        <CreatePagePage
          error=""
          onCreate={onCreate}
          onScopeChange={() => {}}
          pending={false}
          scope={workspaceScope}
          scopes={[workspaceScope]}
        />,
      ),
    );

    const textarea = container.querySelector<HTMLTextAreaElement>('textarea[aria-label="Page question"]');
    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      )?.set;
      if (!textarea || !setValue) throw new Error("Page question input is unavailable.");
      setValue.call(textarea, "Create a reusable recovery guide");
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
      textarea.closest("form")?.dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
    });

    expect(onCreate).toHaveBeenCalledWith(
      "Create a reusable recovery guide",
      workspaceScope,
      "page",
    );
  });

  it("renders generated Markdown and keeps its evidence inspectable", () => {
    const markup = renderToStaticMarkup(
      <KnowledgePage
        onOpenCitation={() => {}}
        page={page()}
      />,
    );

    expect(markup).toContain("Generated page");
    expect(markup).toContain("Follow the <strong>recovery runbook</strong>.");
    expect(markup).toContain('href="#evidence-1"');
    expect(markup).toContain("Saved cited answer");
    expect(markup).toContain("not indexed as source evidence");
    expect(markup).toContain('data-testid="page-reader"');
  });
});
