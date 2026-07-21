import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { Markdown } from "./Markdown.jsx";

describe("Markdown", () => {
  it("renders common Markdown and GFM structures", () => {
    const source = [
      "## Release **status**",
      "",
      "Use `npm test` and [the guide](https://example.com/guide).",
      "",
      "- Prepare",
      "- Verify",
      "",
      "| State | Owner |",
      "| --- | --- |",
      "| Ready | Platform |",
      "",
      "> Review before release.",
    ].join("\n");

    const markup = renderToStaticMarkup(<Markdown>{source}</Markdown>);

    expect(markup).toContain(
      '<h2 id="release-status">Release <strong>status</strong></h2>',
    );
    expect(markup).toContain("<code>npm test</code>");
    expect(markup).toContain('href="https://example.com/guide"');
    expect(markup).toContain("<ul><li>Prepare</li><li>Verify</li></ul>");
    expect(markup).toContain("<table>");
    expect(markup).toContain(
      "<blockquote><p>Review before release.</p></blockquote>",
    );
  });

  it("does not execute raw HTML or unsafe URL protocols", () => {
    const source = [
      '<script>alert("xss")</script>',
      "",
      "[Unsafe](javascript:alert(1))",
    ].join("\n");

    const markup = renderToStaticMarkup(<Markdown>{source}</Markdown>);

    expect(markup).not.toContain("<script>");
    expect(markup).toContain(
      "&lt;script&gt;alert(&quot;xss&quot;)&lt;/script&gt;",
    );
    expect(markup).toContain('<span class="markdown-link-text">Unsafe</span>');
    expect(markup).not.toContain('href="javascript:');
  });

  it("renders inline formatting without nested links in clickable rows", () => {
    const markup = renderToStaticMarkup(
      <Markdown allowLinks={false} as="small" inline>
        **Canonical** [guide](https://example.com)
      </Markdown>,
    );

    expect(markup).toContain('<small class="markdown markdown-inline">');
    expect(markup).toContain("<strong>Canonical</strong>");
    expect(markup).toContain('<span class="markdown-link-text">guide</span>');
    expect(markup).not.toContain("<a ");
  });

  it("omits a canonical document title and offsets its remaining headings", () => {
    const source = [
      "# Payments API",
      "",
      "## Purpose",
      "",
      "Handle **payments** safely.",
    ].join("\n");

    const markup = renderToStaticMarkup(
      <Markdown headingOffset={1} omitLeadingTitle>
        {source}
      </Markdown>,
    );

    expect(markup).not.toContain("<h1>");
    expect(markup).not.toContain("Payments API</h");
    expect(markup).toContain(
      '<span aria-hidden="true" class="markdown-title-anchor" id="payments-api"></span>',
    );
    expect(markup).toContain('<h3 id="purpose">Purpose</h3>');
    expect(markup).toContain("Handle <strong>payments</strong> safely.");
  });

  it("renders GFM task state as disabled accessible checkboxes", () => {
    const markup = renderToStaticMarkup(
      <Markdown>{"- [x] Imported\n- [ ] Needs review"}</Markdown>,
    );

    expect(markup).toContain(
      '<input aria-label="Completed task" disabled="" type="checkbox" checked=""/>',
    );
    expect(markup).toContain(
      '<input aria-label="Incomplete task" disabled="" type="checkbox"/>',
    );
    expect(markup.match(/type="checkbox"/g)).toHaveLength(2);
  });

  it("links local headings without pretending repository-relative files are web routes", () => {
    const markup = renderToStaticMarkup(
      <Markdown>
        {[
          "## Purpose",
          "",
          "See [purpose](#purpose) and [the repository guide](./README.md).",
          "",
          "![Diagram](./docs/diagram.png)",
        ].join("\n")}
      </Markdown>,
    );

    expect(markup).toContain('<h2 id="purpose">Purpose</h2>');
    expect(markup).toContain('href="#purpose"');
    expect(markup).toContain("markdown-relative-link");
    expect(markup).not.toContain('href="./README.md"');
    expect(markup).toContain("markdown-image-fallback");
    expect(markup).not.toContain('<img alt="Diagram"');
  });

  it("uses GitHub-style suffixes for duplicate anchors", () => {
    const markup = renderToStaticMarkup(
      <Markdown>
        {[
          "## Repeat",
          "",
          "## Repeat",
          "",
          "## Repeat",
          "",
          "[Second](#repeat-1)",
        ].join("\n")}
      </Markdown>,
    );

    expect(markup).toContain('<h2 id="repeat">Repeat</h2>');
    expect(markup).toContain('<h2 id="repeat-1">Repeat</h2>');
    expect(markup).toContain('<h2 id="repeat-2">Repeat</h2>');
    expect(markup).toContain('href="#repeat-1"');
  });

  it("turns repository-relative references into contextual handoffs", () => {
    const markup = renderToStaticMarkup(
      <Markdown
        onRepositoryReference={() => {}}
        sourceLocator="payments-api/docs/overview.md"
      >
        {[
          "See [the guide](../README.md#usage).",
          "",
          "![Architecture](/images/architecture.png)",
        ].join("\n")}
      </Markdown>,
    );

    expect(markup).toContain("markdown-repository-link");
    expect(markup).toContain("Repository file: payments-api/README.md");
    expect(markup).toContain("markdown-repository-image");
    expect(markup).toContain("payments-api/images/architecture.png");
    expect(markup).not.toContain('href="../README.md');
    expect(markup).not.toContain('<img alt="Architecture"');
  });

  it("does not auto-load remote images in inline summaries", () => {
    const markup = renderToStaticMarkup(
      <Markdown as="span" inline>
        Summary ![tracking pixel](https://example.com/pixel.gif)
      </Markdown>,
    );

    expect(markup).toContain("tracking pixel");
    expect(markup).not.toContain("<img");
    expect(markup).not.toContain("pixel.gif");
  });

  it("never fetches external evidence images, even when image rendering is requested", () => {
    const markup = renderToStaticMarkup(
      <Markdown allowImages>
        Evidence ![architecture](https://tracking.example/internal-diagram.png)
      </Markdown>,
    );

    expect(markup).toContain("External image not loaded: architecture");
    expect(markup).not.toContain("<img");
    expect(markup).not.toContain("tracking.example");
    expect(markup).not.toContain("internal-diagram.png");
  });

  it("only links rigorously parsed absolute and action URLs", () => {
    const markup = renderToStaticMarkup(
      <Markdown>
        {[
          "[Valid](https://example.com/docs)",
          "[Mail](mailto:help@example.com)",
          "[Malformed](http:evil.example)",
          "[Protocol-relative](//example.com/trap)",
        ].join(" · ")}
      </Markdown>,
    );

    expect(markup).toContain('href="https://example.com/docs"');
    expect(markup).toContain('rel="noreferrer noopener"');
    expect(markup).toContain('target="_blank"');
    expect(markup).toContain('href="mailto:help@example.com"');
    expect(markup).not.toContain('href="http:evil.example"');
    expect(markup).not.toContain('href="//example.com/trap"');
  });
});
