import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { canonicalMatchSnippet, SearchDialog } from "./SearchDialog";
import type { SearchResultDocument } from "./SearchDialog";

const document: SearchResultDocument = {
  bodyMarkdown: [
    "# Payments API",
    "",
    "## Retry policy",
    "",
    "Use **exponential backoff** for transient settlement failures.",
  ].join("\n"),
  id: "doc-payments",
  kind: "markdown",
  title: "Payments API",
  summary: "Processes customer payments.",
};

describe("SearchDialog", () => {
  it("explains a result found only in canonical Markdown", () => {
    const markup = renderToStaticMarkup(
      <SearchDialog
        isOpen
        onAsk={() => {}}
        onClose={() => {}}
        onQueryChange={() => {}}
        onSelect={() => {}}
        query="exponential backoff"
        results={[{ document, matchedFields: ["markdown"], score: 8 }]}
        workspaceName="Acme"
      />,
    );

    expect(markup).toContain("Canonical page match");
    expect(markup).toContain("Use exponential backoff for transient");
    expect(markup).not.toContain("**exponential backoff**");
  });

  it("does not replace a normal summary match with body context", () => {
    const markup = renderToStaticMarkup(
      <SearchDialog
        isOpen
        onAsk={() => {}}
        onClose={() => {}}
        onQueryChange={() => {}}
        onSelect={() => {}}
        query="payments"
        results={[
          { document, matchedFields: ["name", "summary", "markdown"], score: 40 },
        ]}
        workspaceName="Acme"
      />,
    );

    expect(markup).not.toContain("Canonical page match");
    expect(markup).toContain("Processes customer payments.");
  });

  it("returns a bounded, plain-text canonical snippet", () => {
    expect(
      canonicalMatchSnippet(
        "## Heading\n\n[Retry guide](./retry.md) uses `backoff`.",
        "backoff",
        30,
      ),
    ).toBe("Retry guide uses backoff.");
  });

  it("announces permission-filtered retrieval while search is running", () => {
    const markup = renderToStaticMarkup(
      <SearchDialog
        isOpen
        loading
        onAsk={() => {}}
        onClose={() => {}}
        onQueryChange={() => {}}
        onSelect={() => {}}
        query="rollback"
        results={[]}
        workspaceName="Acme"
      />,
    );

    expect(markup).toContain("Searching permission-filtered knowledge");
    expect(markup).toContain("lexical, semantic, and code retrieval");
    expect(markup).toContain('aria-busy="true"');
  });
});
