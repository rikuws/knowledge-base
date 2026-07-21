import { describe, expect, it } from "vitest";
import {
  answerPath,
  buildAskPath,
  documentPath,
  pagePath,
  parseRoute,
} from "./router";

describe("knowledge routes", () => {
  it("parses stable evidence and agent-view routes", () => {
    expect(parseRoute("/documents/payments%2Foverview", "?view=agent")).toMatchObject({
      name: "document",
      id: "payments/overview",
      view: "agent",
    });
    expect(parseRoute("/unsupported/path", "")).toMatchObject({
      name: "not-found",
    });
    expect(documentPath("payments/overview", "agent")).toBe(
      "/documents/payments%2Foverview?view=agent",
    );
    expect(answerPath("answer-1", "agent")).toBe("/answers/answer-1?view=agent");
    expect(pagePath("page/one")).toBe("/pages/page%2Fone");
    expect(parseRoute("/pages", "")).toMatchObject({ name: "pages" });
    expect(parseRoute("/pages/new", "")).toMatchObject({ name: "page-new" });
    expect(parseRoute("/pages/page%2Fone", "")).toMatchObject({
      name: "page",
      id: "page/one",
    });
    expect(parseRoute("/browse", "")).toMatchObject({
      name: "browse",
      kind: "knowledge",
    });
  });

  it("never serializes questions or scope names into the ask URL", () => {
    const path = buildAskPath("Why did confidential checkout change?", {
      type: "project",
      id: "checkout-refresh",
      label: "Confidential checkout refresh",
    });
    const url = new URL(path, "https://knowledge.example");

    expect(path).toBe("/ask");
    expect(path).not.toContain("confidential");
    expect(parseRoute(url.pathname, url.search)).toEqual({
      name: "ask",
      view: "page",
      key: "ask",
    });
    const nonCanonical = parseRoute("/ask", "?q=secret&scopeLabel=Secret");
    expect(nonCanonical).not.toHaveProperty("question");
    expect("canonicalize" in nonCanonical && nonCanonical.canonicalize).toBe(true);
  });
});
