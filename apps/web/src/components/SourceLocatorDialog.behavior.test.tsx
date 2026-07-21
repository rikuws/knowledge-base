// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { SourceLocatorDialog } from "./SourceLocatorDialog";

describe("SourceLocatorDialog behavior", () => {
  let container: HTMLDivElement;
  let root: Root;
  let trigger: HTMLButtonElement;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    trigger = document.createElement("button");
    document.body.append(trigger);
    trigger.focus();
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    trigger.remove();
    Reflect.deleteProperty(navigator, "clipboard");
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  it("copies the safe repository path and closes on Escape", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });
    const onClose = vi.fn();
    const onCopied = vi.fn();
    await act(async () => root.render(
      <SourceLocatorDialog
        isOpen
        locator="payments/docs/rollback.md"
        onClose={onClose}
        onCopied={onCopied}
        title="Rollback guide"
      />,
    ));

    const copy = [...container.querySelectorAll("button")]
      .find((button) => button.textContent?.includes("Copy path"));
    expect(copy).toBeDefined();
    expect(document.activeElement).toBe(copy);
    await act(async () => copy?.click());
    expect(writeText).toHaveBeenCalledWith("payments/docs/rollback.md");
    expect(onCopied).toHaveBeenCalledWith("Source path copied", "success");
    expect(copy?.textContent).toContain("Copied");

    const dialog = container.querySelector<HTMLElement>('[role="dialog"]');
    expect(dialog).not.toBeNull();
    await act(async () => dialog?.dispatchEvent(
      new KeyboardEvent("keydown", { bubbles: true, cancelable: true, key: "Escape" }),
    ));
    expect(onClose).toHaveBeenCalledOnce();
  });

  it("reports clipboard denial without exposing another action", async () => {
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText: vi.fn().mockRejectedValue(new Error("denied")) },
    });
    const onCopied = vi.fn();
    await act(async () => root.render(
      <SourceLocatorDialog
        isOpen
        locator="payments/docs/rollback.md"
        onClose={() => {}}
        onCopied={onCopied}
        title="Rollback guide"
      />,
    ));

    const copy = [...container.querySelectorAll("button")]
      .find((button) => button.textContent?.includes("Copy path"));
    expect(copy).toBeDefined();
    await act(async () => copy?.click());

    expect(onCopied).toHaveBeenCalledWith(
      "Copy unavailable — select the path in the dialog",
      "error",
    );
    expect(copy?.textContent).toContain("Copy path");
  });
});
