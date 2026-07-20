// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  CreatePagePage,
  KnowledgePage,
  PagesPage,
} from "./PagesPage.jsx";

const workspaceScope = { type: "workspace", label: "All knowledge" };

function page() {
  return {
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
        locator: "support/recovery.md",
        documentId: "document-recovery",
        authority: "authoritative",
        freshness: { status: "current", label: "Current" },
      },
    ],
    createdAt: "2026-07-19T10:00:00Z",
  };
}

describe("generated pages", () => {
  let container;
  let root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    delete globalThis.IS_REACT_ACT_ENVIRONMENT;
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

    const textarea = container.querySelector('textarea[aria-label="Page question"]');
    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      ).set;
      setValue.call(textarea, "Create a reusable recovery guide");
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
      textarea.closest("form").dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
    });

    expect(onCreate).toHaveBeenCalledWith(
      "Create a reusable recovery guide",
      workspaceScope,
      "balanced",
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
