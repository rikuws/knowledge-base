// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { SearchDialog } from "./SearchDialog";
import type { SearchResult } from "./SearchDialog";

const result: SearchResult = {
  document: {
    bodyMarkdown: "# Recovery",
    id: "recovery-guide",
    kind: "markdown",
    summary: "Recover safely.",
    title: "Recovery guide",
  },
  matchedFields: ["title"],
  score: 12,
};

describe("SearchDialog keyboard behavior", () => {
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

  it("opens the first matching result on Enter", async () => {
    const onAsk = vi.fn();
    const onSelect = vi.fn();
    await act(async () => root.render(
      <SearchDialog
        isOpen
        onAsk={onAsk}
        onClose={() => {}}
        onQueryChange={() => {}}
        onSelect={onSelect}
        query="recovery"
        results={[result]}
        workspaceName="Acme"
      />,
    ));

    const input = container.querySelector("input");
    expect(input).not.toBeNull();
    await act(async () => input?.dispatchEvent(
      new KeyboardEvent("keydown", { bubbles: true, cancelable: true, key: "Enter" }),
    ));

    expect(onSelect).toHaveBeenCalledWith("recovery-guide");
    expect(onAsk).not.toHaveBeenCalled();
  });

  it("asks only when Enter has no result to open", async () => {
    const onAsk = vi.fn();
    await act(async () => root.render(
      <SearchDialog
        isOpen
        onAsk={onAsk}
        onClose={() => {}}
        onQueryChange={() => {}}
        onSelect={() => {}}
        query="unanswered question"
        results={[]}
        workspaceName="Acme"
      />,
    ));

    const input = container.querySelector("input");
    expect(input).not.toBeNull();
    await act(async () => input?.dispatchEvent(
      new KeyboardEvent("keydown", { bubbles: true, cancelable: true, key: "Enter" }),
    ));

    expect(onAsk).toHaveBeenCalledWith("unanswered question");
  });
});
