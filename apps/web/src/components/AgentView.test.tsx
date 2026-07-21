// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AgentView } from "./AgentView";

describe("AgentView", () => {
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
    Reflect.deleteProperty(navigator, "clipboard");
  });

  function buttonWithText(text: string) {
    const button = [...container.querySelectorAll("button")]
      .find((candidate) => candidate.textContent?.trim() === text);
    if (!button) throw new Error(`Expected button labelled ${text}`);
    return button;
  }

  it("switches formats and copies the currently visible context", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });
    const onCopied = vi.fn();
    const onOpenSourceLocator = vi.fn();
    const onShowPage = vi.fn();
    await act(async () => root.render(
      <AgentView
        canonicalPath="/documents/rollback-guide"
        json={'{"id":"rollback-guide"}'}
        markdown="# Rollback guide"
        onCopied={onCopied}
        onOpenSourceLocator={onOpenSourceLocator}
        onOpenSource={() => {}}
        onShowPage={onShowPage}
        sourceLocator="payments/docs/rollback.md"
        subject={{ id: "rollback-guide", title: "Rollback guide" }}
      />,
    ));

    await act(async () => buttonWithText("JSON").click());
    await act(async () => buttonWithText("Copy context").click());
    await act(async () => buttonWithText("Source path").click());
    await act(async () => buttonWithText("View page").click());

    expect(container.querySelector("code")?.textContent).toBe('{"id":"rollback-guide"}');
    expect(writeText).toHaveBeenCalledWith('{"id":"rollback-guide"}');
    expect(onCopied).toHaveBeenCalledWith("Agent context copied", "success");
    expect(onOpenSourceLocator).toHaveBeenCalledOnce();
    expect(onShowPage).toHaveBeenCalledOnce();
  });

  it("reports clipboard failures and keeps source navigation explicit", async () => {
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText: vi.fn().mockRejectedValue(new Error("denied")) },
    });
    const onCopied = vi.fn();
    const onOpenSource = vi.fn();
    await act(async () => root.render(
      <AgentView
        json="{}"
        markdown="# Answer"
        onCopied={onCopied}
        onOpenSource={onOpenSource}
        onShowPage={() => {}}
        subject={{ id: "answer", question: "What changed?" }}
      />,
    ));

    await act(async () => buttonWithText("Copy context").click());
    await act(async () => buttonWithText("Open source").click());

    expect(onCopied).toHaveBeenCalledWith("Copy unavailable in this browser", "error");
    expect(onOpenSource).toHaveBeenCalledOnce();
    expect(container.textContent).toContain("Authority and provenance included");
  });
});
