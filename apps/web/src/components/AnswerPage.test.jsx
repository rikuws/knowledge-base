// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import { renderToStaticMarkup } from "react-dom/server";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AnswerPage } from "./AnswerPage.jsx";

const scopes = [
  { type: "workspace", label: "All knowledge" },
  { type: "project", id: "checkout", label: "Checkout refresh" },
];

function answer(overrides = {}) {
  return {
    id: "answer-1",
    question: "How do we recover checkout?",
    answerMarkdown: "Follow the **recovery runbook**. [1]",
    insufficientEvidence: false,
    scope: scopes[1],
    citations: [
      {
        id: "citation-1",
        number: 1,
        title: "Checkout recovery",
        excerpt: "Restart the worker only after checking the queue depth.",
        locator: "checkout/support/recovery.md",
        documentId: "doc-recovery",
        authority: "authoritative",
        freshness: { status: "current", label: "Current" },
      },
    ],
    followUps: ["Which queue metric should I inspect?"],
    createdAt: "2026-07-18T08:00:00.000Z",
    warnings: [],
    ...overrides,
  };
}

describe("AnswerPage", () => {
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

  it("renders Markdown, numbered citations, scope, freshness, and follow-ups", () => {
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer()}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("Follow the <strong>recovery runbook</strong>.");
    expect(markup).toContain('href="#evidence-1"');
    expect(markup).toContain('id="evidence-1"');
    expect(markup).toContain("citation-number\">1");
    expect(markup).toContain("checkout/support/recovery.md");
    expect(markup).not.toContain("Restart the worker only after checking the queue depth.");
    expect(markup).toContain("Checkout refresh");
    expect(markup).toContain("Current");
    expect(markup).toContain("Which queue metric should I inspect?");
  });

  it("keeps code evidence compact while preserving its source and trust state", () => {
    const rawCode = "private fun authenticate() { return secretProvider.read() }".repeat(10);
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({
          citations: [
            {
              ...answer().citations[0],
              title:
                "backend/example-service/src/main/kotlin/com/example/security/ExtremelyLongAuthenticationProvider.kt",
              locator:
                "repo_0123456789abcdef/backend/example-service/src/main/kotlin/com/example/security/ExtremelyLongAuthenticationProvider.kt#L329-L351",
              excerpt: rawCode,
            },
          ],
        })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain(">ExtremelyLongAuthenticationProvider.kt</strong>");
    expect(markup).toContain(
      "backend/example-service/src/main/kotlin/com/example/security/ExtremelyLongAuthenticationProvider.kt#L329-L351",
    );
    expect(markup).not.toContain("repo_0123456789abcdef");
    expect(markup).not.toContain(rawCode);
    expect(markup).toContain("Authoritative");
    expect(markup).toContain("Current");
    expect(markup).toContain(
      'aria-label="Open evidence 1: ExtremelyLongAuthenticationProvider.kt"',
    );
  });

  it("does not turn citation-like text in code or normal Markdown links into evidence links", () => {
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({
          answerMarkdown:
            "Inspect [1], keep `[1]` literal, and retain [1](https://example.com/source).",
        })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenCitation={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup.match(/href="#evidence-1"/gu)).toHaveLength(1);
    expect(markup).toContain("<code>[1]</code>");
    expect(markup).toContain('href="https://example.com/source"');
  });

  it("opens safe locator-only evidence through the citation callback", async () => {
    const locatorCitation = {
      ...answer().citations[0],
      documentId: undefined,
      locator: "checkout/support/recovery.md",
    };
    const onOpenCitation = vi.fn();

    await act(async () =>
      root.render(
        <AnswerPage
          answer={answer({ citations: [locatorCitation] })}
          onAsk={() => {}}
          onFeedback={() => {}}
          onOpenCitation={onOpenCitation}
          onScopeChange={() => {}}
          scope={scopes[1]}
          scopes={scopes}
        />,
      ),
    );

    const card = container.querySelector("button#evidence-1");
    expect(card).not.toBeNull();
    await act(async () => card.click());
    expect(onOpenCitation).toHaveBeenCalledWith(locatorCitation);
  });

  it("makes abstention explicit and does not fabricate a citation list", () => {
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({
          answerMarkdown: "No supported answer was found.",
          citations: [],
          followUps: [],
          insufficientEvidence: true,
        })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("Insufficient evidence");
    expect(markup).toContain("has not filled the gap with general model knowledge");
    expect(markup).toContain("No source excerpt met the evidence threshold");
  });

  it("shows safe fixed copy when answer synthesis falls back", () => {
    const rawWarning =
      "Model answer synthesis was unavailable; deterministic synthesis was used";
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({ warnings: [rawWarning] })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("Answer synthesis used a fallback");
    expect(markup).toContain("assembled directly from the evidence below");
    expect(markup).toContain('aria-label="Answer preparation warning"');
    expect(markup).not.toContain(rawWarning);
    expect(markup).not.toContain("Answer grounded in permission-allowed workspace evidence");
  });

  it("identifies an unavailable CocoIndex channel as reduced semantic code coverage", () => {
    const rawWarning =
      "Retrieval channel 'cocoindex-code-semantic' was unavailable";
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({ warnings: [rawWarning] })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("Semantic code search was unavailable");
    expect(markup).toContain("prepared without semantic code-search results");
    expect(markup).toContain('aria-label="Answer preparation warning"');
    expect(markup).not.toContain("Answer prepared with reduced coverage");
    expect(markup).not.toContain(rawWarning);
  });

  it("discloses both fallback synthesis and unavailable semantic code search", () => {
    const synthesisWarning =
      "Model answer synthesis was unavailable; deterministic synthesis was used";
    const cocoIndexWarning =
      "Retrieval channel 'cocoindex-code-semantic' was unavailable";
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({ warnings: [synthesisWarning, cocoIndexWarning] })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("fallback synthesis with reduced search coverage");
    expect(markup).toContain("Semantic code search was unavailable");
    expect(markup).toContain("assembled directly from the remaining accessible evidence");
    expect(markup).toContain('aria-label="Answer preparation warning"');
    expect(markup).not.toContain(synthesisWarning);
    expect(markup).not.toContain(cocoIndexWarning);
  });

  it("never renders raw or unbounded warning content", () => {
    const rawWarning = `provider diagnostic: ${"private-detail-".repeat(1_000)}`;
    const markup = renderToStaticMarkup(
      <AnswerPage
        answer={answer({ warnings: [rawWarning] })}
        onAsk={() => {}}
        onFeedback={() => {}}
        onOpenDocument={() => {}}
        onScopeChange={() => {}}
        scope={scopes[1]}
        scopes={scopes}
      />,
    );

    expect(markup).toContain("Answer prepared with reduced coverage");
    expect(markup).toContain("evidence that remained accessible");
    expect(markup).not.toContain("provider diagnostic");
    expect(markup).not.toContain("private-detail");
  });
});
