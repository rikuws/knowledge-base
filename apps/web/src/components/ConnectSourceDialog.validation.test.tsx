// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ConnectSourceDialog } from "./ConnectSourceDialog";

function updateField(container: HTMLElement, name: string, value: string) {
  const field = container.querySelector<HTMLInputElement>(`[name="${name}"]`);
  const setValue = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")?.set;
  if (!field || !setValue) throw new Error(`Input ${name} is unavailable.`);
  setValue.call(
    field,
    value,
  );
  field.dispatchEvent(new Event("input", { bubbles: true }));
}

describe("ConnectSourceDialog repository path validation", () => {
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

  it.each([
    ["https://github.com/acme/product.git", "not a repository URL"],
    ["~/Dev/product", "fully expanded"],
  ])("keeps the dialog open for invalid repository path %s", async (path, message) => {
    const onClose = vi.fn();
    const onSubmit = vi.fn();
    await act(async () => root.render(
      <ConnectSourceDialog
        isOpen
        onClose={onClose}
        onSubmit={onSubmit}
      />,
    ));

    await act(async () => {
      updateField(container, "name", "Product repository");
      updateField(container, "root", path);
    });
    await act(async () => {
      container.querySelector("form")?.dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
    });

    expect(onSubmit).not.toHaveBeenCalled();
    expect(onClose).not.toHaveBeenCalled();
    expect(container.querySelector('[role="alert"]')?.textContent).toContain(message);
  });
});
