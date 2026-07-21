// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Sidebar } from "./Sidebar";
import type { SidebarProps } from "./Sidebar";

const brand = { logoSrc: "", showWorkspaceName: true, title: "Knowledge" };

describe("Sidebar mobile dialog behavior", () => {
  let container: HTMLDivElement;
  let root: Root;
  let trigger: HTMLButtonElement;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    trigger = document.createElement("button");
    trigger.textContent = "Open navigation";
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
    document.body.style.overflow = "";
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  function renderSidebar(overrides: Partial<SidebarProps> = {}) {
    return root.render(
      <Sidebar
        activeSection="ask"
        brand={brand}
        hasProjects
        isOpen
        onClose={() => {}}
        onNavigate={() => {}}
        runtimeMode="live"
        workspaceName="Engineering"
        {...overrides}
      />,
    );
  }

  it("traps focus, closes on Escape, and restores the opener", async () => {
    const onClose = vi.fn();
    await act(async () => renderSidebar({ onClose }));

    const dialog = container.querySelector<HTMLElement>('[role="dialog"]');
    if (!dialog) throw new Error("Expected the open navigation dialog");
    const focusable = [...dialog.querySelectorAll("button")];
    expect(document.activeElement).toBe(focusable[0]);
    expect(document.body.style.overflow).toBe("hidden");

    const lastFocusable = focusable.at(-1);
    if (!lastFocusable) throw new Error("Expected focusable navigation controls");
    lastFocusable.focus();
    await act(async () => document.dispatchEvent(
      new KeyboardEvent("keydown", { bubbles: true, cancelable: true, key: "Tab" }),
    ));
    expect(document.activeElement).toBe(focusable[0]);

    await act(async () => document.dispatchEvent(
      new KeyboardEvent("keydown", { bubbles: true, cancelable: true, key: "Escape" }),
    ));
    expect(onClose).toHaveBeenCalledOnce();

    await act(async () => renderSidebar({ isOpen: false, onClose }));
    expect(document.activeElement).toBe(trigger);
    expect(document.body.style.overflow).toBe("");
  });

  it("navigates to an explicit section and closes the drawer", async () => {
    const onClose = vi.fn();
    const onNavigate = vi.fn();
    await act(async () => renderSidebar({ onClose, onNavigate }));

    const projects = [...container.querySelectorAll("button")]
      .find((button) => button.textContent?.trim() === "Projects");
    if (!projects) throw new Error("Expected the Projects navigation button");
    await act(async () => projects.click());

    expect(onNavigate).toHaveBeenCalledWith("projects");
    expect(onClose).toHaveBeenCalledOnce();
  });
});
