// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { KnowledgeApiClient } from "./api-client";
import type { KnowledgeClient } from "./api-client";
import { normalizeAnswer, normalizeBootstrap } from "./contracts";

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

function bootstrap(answerSynthesis?: string) {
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
      ...(answerSynthesis ? { answerSynthesis } : {}),
    },
  });
}

describe("App ask privacy", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(matchMedia);
    window.scrollTo = vi.fn();
    window.history.replaceState({}, "", "/");
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    window.history.replaceState({}, "", "/");
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
    vi.restoreAllMocks();
  });

  it("posts the pending question without placing it in history or the URL", async () => {
    const question = "Why is confidential Project Lark delayed?";
    const answer = normalizeAnswer({
      id: "answer-private",
      question,
      answerMarkdown: "Insufficient evidence.",
      insufficientEvidence: true,
      scope: { type: "workspace", label: "All knowledge" },
      citations: [],
      followUps: [],
    });
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      ask: vi.fn(async () => answer),
      getAnswer: vi.fn(async () => answer),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
    } satisfies Partial<KnowledgeClient>);
    const pushState = vi.spyOn(window.history, "pushState");

    await act(async () => root.render(<App client={client} initialBootstrap={bootstrap()} />));
    const textarea = container.querySelector<HTMLTextAreaElement>(
      'textarea[aria-label="Question"]',
    );
    if (!textarea) throw new Error("Expected the question textarea.");
    const form = textarea.closest("form");
    if (!form) throw new Error("Expected the question form.");
    const detailed = container.querySelector<HTMLInputElement>(
      'input[name$="-answer-detail"][value="detailed"]',
    );
    if (!detailed) throw new Error("Expected the detailed answer option.");

    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      )?.set;
      if (!setValue) throw new Error("Expected the textarea value setter.");
      setValue.call(textarea, question);
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
      detailed.click();
      form.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
      await new Promise((resolve) => setTimeout(resolve, 0));
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.ask).toHaveBeenCalledWith(
      {
        question,
        scope: { type: "workspace", label: "All knowledge" },
        detail: "detailed",
      },
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(pushState).toHaveBeenCalledWith({}, "", "/ask");
    expect(pushState.mock.calls.flat().join(" ")).not.toContain("Project Lark");
    expect(window.location.pathname).toBe("/answers/answer-private");
    expect(window.location.search).toBe("");
  });

  it("discloses remote Copilot CLI inference on the Ask page", async () => {
    window.history.replaceState({}, "", "/ask");
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
    } satisfies Partial<KnowledgeClient>);

    await act(async () =>
      root.render(
        <App
          client={client}
          initialBootstrap={bootstrap("copilot-cli:gpt-5.5:xhigh")}
        />,
      ),
    );

    const disclosure = container.querySelector<HTMLElement>('[role="note"]');
    expect(disclosure?.textContent).toContain("Demo inference:");
    expect(disclosure?.textContent).toContain(
      "sends your question and permission-filtered evidence",
    );
    expect(disclosure?.textContent).toContain("remote GitHub Copilot inference");
  });
});
