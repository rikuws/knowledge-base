import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { dialogTabTarget, SourceLocatorDialog } from "./SourceLocatorDialog.jsx";

describe("SourceLocatorDialog", () => {
  it("shows one honest action for a repository-relative source", () => {
    const markup = renderToStaticMarkup(
      <SourceLocatorDialog
        isOpen
        locator="payments-api/overview.md"
        onClose={() => {}}
        onCopied={() => {}}
        title="Payments API"
      />,
    );

    expect(markup).toContain("Payments API");
    expect(markup).toContain("payments-api/overview.md");
    expect(markup).toContain("Copy path");
    expect(markup.match(/Copy path/gu)).toHaveLength(1);
    expect(markup).toContain("indexed, read-only view");
    expect(markup).not.toContain("Edit at source");
  });

  it("does not render an unsafe or missing locator", () => {
    expect(renderToStaticMarkup(
      <SourceLocatorDialog isOpen onClose={() => {}} onCopied={() => {}} />,
    )).toBe("");
    expect(renderToStaticMarkup(
      <SourceLocatorDialog
        isOpen
        locator={"payments-api/overview.md\nopen -a Calculator"}
        onClose={() => {}}
        onCopied={() => {}}
      />,
    )).toBe("");
  });

  it("describes repository references without claiming to open them", () => {
    const markup = renderToStaticMarkup(
      <SourceLocatorDialog
        intent="reference"
        isOpen
        locator="payments-api/docs/diagram.png"
        onClose={() => {}}
        onCopied={() => {}}
        title="Diagram"
      />,
    );

    expect(markup).toContain("Repository reference");
    expect(markup).toContain("same repository");
    expect(markup).not.toContain("Edit Diagram");
  });

  it("wraps keyboard focus at both ends of the dialog", () => {
    const first = { id: "first" };
    const middle = { id: "middle" };
    const last = { id: "last" };
    const elements = [first, middle, last];

    expect(dialogTabTarget(elements, last, false)).toBe(first);
    expect(dialogTabTarget(elements, first, true)).toBe(last);
    expect(dialogTabTarget(elements, middle, false)).toBeUndefined();
  });
});
