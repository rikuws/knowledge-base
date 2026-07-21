// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AskComposer, type AskHandler } from "./AskComposer";

describe("AskComposer keyboard submission", () => {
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
    vi.restoreAllMocks();
  });

  async function renderComposer(onAsk: AskHandler) {
    await act(async () => {
      root.render(
        <AskComposer
          onAsk={onAsk}
          onScopeChange={() => {}}
          scope={{ type: "workspace", label: "All knowledge" }}
          scopes={[{ type: "workspace", label: "All knowledge" }]}
        />,
      );
    });
    const textarea = container.querySelector<HTMLTextAreaElement>("textarea");
    if (!textarea) throw new Error("Expected the question textarea.");
    return textarea;
  }

  async function enterQuestion(textarea: HTMLTextAreaElement, question: string) {
    await act(async () => {
      const setValue = Object.getOwnPropertyDescriptor(
        HTMLTextAreaElement.prototype,
        "value",
      )?.set;
      if (!setValue) throw new Error("Expected the textarea value setter.");
      setValue.call(textarea, question);
      textarea.dispatchEvent(new Event("input", { bubbles: true }));
    });
  }

  it("submits a non-empty question when Enter is pressed", async () => {
    const onAsk = vi.fn();
    const textarea = await renderComposer(onAsk);
    await enterQuestion(textarea, "How do we recover payments?");

    const enter = new KeyboardEvent("keydown", {
      bubbles: true,
      cancelable: true,
      key: "Enter",
    });
    await act(async () => {
      textarea.dispatchEvent(enter);
    });

    expect(enter.defaultPrevented).toBe(true);
    expect(onAsk).toHaveBeenCalledWith(
      "How do we recover payments?",
      { type: "workspace", label: "All knowledge" },
      "balanced",
    );
  });

  it("keeps Shift+Enter available for inserting a new line", async () => {
    const onAsk = vi.fn();
    const textarea = await renderComposer(onAsk);
    await enterQuestion(textarea, "First line");

    const shiftEnter = new KeyboardEvent("keydown", {
      bubbles: true,
      cancelable: true,
      key: "Enter",
      shiftKey: true,
    });
    await act(async () => {
      textarea.dispatchEvent(shiftEnter);
    });

    expect(shiftEnter.defaultPrevented).toBe(false);
    expect(onAsk).not.toHaveBeenCalled();
  });
});
