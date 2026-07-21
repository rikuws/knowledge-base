import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { normalizeDocument } from "../contracts";
import { CatalogPage } from "./CatalogPage";

const documents = [
  normalizeDocument({
    authority: "authoritative",
    freshness: { status: "current", label: "Current" },
    id: "guide",
    kind: "markdown",
    summary: "A source-backed knowledge page.",
    tags: [],
    title: "Recovery guide",
    updatedAt: "2026-07-18T09:30:00.000Z",
  }),
  normalizeDocument({
    authority: "authoritative",
    freshness: { status: "current", label: "Current" },
    id: "code",
    kind: "code",
    summary: "A source-backed knowledge page.",
    tags: [],
    title: "RecoveryCoordinator.kt",
    updatedAt: "2026-07-18T09:30:00.000Z",
  }),
];

describe("CatalogPage", () => {
  it("uses a semantic table and keeps code out of the default knowledge catalog", () => {
    const markup = renderToStaticMarkup(
      <CatalogPage
        documents={documents}
        kind="knowledge"
        onKindChange={() => {}}
        onLoadMore={() => {}}
        onSelectDocument={() => {}}
        total={2065}
      />,
    );

    expect(markup).toContain('<table class="catalog-data-table">');
    expect(markup).toContain('<th scope="col">Document</th>');
    expect(markup).toContain("Recovery guide");
    expect(markup).not.toContain("RecoveryCoordinator.kt");
    expect(markup).toContain("1 matching · 2 of 2065 loaded");
    expect(markup).toContain("No owner");
  });

  it("makes raw indexed records available through an explicit filter", () => {
    const markup = renderToStaticMarkup(
      <CatalogPage
        documents={documents}
        kind="all"
        onKindChange={() => {}}
        onSelectDocument={() => {}}
        total={2}
      />,
    );

    expect(markup).toContain("RecoveryCoordinator.kt");
    expect(markup).toContain("All indexed records");
  });
});
