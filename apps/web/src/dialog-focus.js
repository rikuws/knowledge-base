export const FOCUSABLE_SELECTOR = [
  "a[href]",
  "button:not([disabled])",
  "input:not([disabled])",
  "select:not([disabled])",
  "textarea:not([disabled])",
  '[tabindex]:not([tabindex="-1"])',
].join(",");

export function dialogTabTarget(elements, activeElement, shiftKey) {
  if (elements.length === 0) return undefined;
  const currentIndex = elements.indexOf(activeElement);
  if (currentIndex === -1) return shiftKey ? elements.at(-1) : elements[0];
  if (shiftKey && currentIndex <= 0) return elements.at(-1);
  if (!shiftKey && currentIndex === elements.length - 1) return elements[0];
  return undefined;
}

export function trapDialogTab(event, dialog) {
  if (event.key !== "Tab") return false;
  const focusable = Array.from(
    dialog?.querySelectorAll(FOCUSABLE_SELECTOR) ?? [],
  );
  const target = dialogTabTarget(
    focusable,
    document.activeElement,
    event.shiftKey,
  );
  if (!target) return false;
  event.preventDefault();
  target.focus();
  return true;
}
