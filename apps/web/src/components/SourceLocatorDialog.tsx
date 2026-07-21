import { Check, Copy, FileCode, X } from "@phosphor-icons/react";
import { useEffect, useRef, useState, type KeyboardEvent } from "react";
import { dialogTabTarget, trapDialogTab } from "../dialog-focus";
import { isSafeSourceLocator } from "../source-locator";

export { dialogTabTarget };

export interface SourceLocatorDialogProps {
  isOpen: boolean;
  intent?: "source" | "reference";
  locator?: string;
  onClose: () => void;
  onCopied: (message: string, tone: "success" | "error") => void;
  title?: string;
}

export function SourceLocatorDialog({
  isOpen,
  intent = "source",
  locator,
  onClose,
  onCopied,
  title,
}: SourceLocatorDialogProps) {
  const copyButtonRef = useRef<HTMLButtonElement>(null);
  const dialogRef = useRef<HTMLElement>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const [copied, setCopied] = useState(false);
  const safeLocator = isSafeSourceLocator(locator) ? locator : undefined;

  useEffect(() => {
    if (!isOpen || !safeLocator) return;
    previousFocusRef.current = document.activeElement instanceof HTMLElement
      ? document.activeElement
      : null;
    setCopied(false);
    copyButtonRef.current?.focus();
    return () => {
      const previous = previousFocusRef.current;
      if (previous?.isConnected && typeof previous.focus === "function") {
        previous.focus();
      }
    };
  }, [isOpen, safeLocator]);

  if (!isOpen || !safeLocator) return null;

  function handleDialogKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.key === "Escape") {
      event.preventDefault();
      event.stopPropagation();
      onClose();
      return;
    }
    trapDialogTab(event, dialogRef.current);
  }

  async function copyLocator(locatorToCopy: string) {
    try {
      await navigator.clipboard.writeText(locatorToCopy);
      setCopied(true);
      onCopied("Source path copied", "success");
    } catch {
      setCopied(false);
      onCopied("Copy unavailable — select the path in the dialog", "error");
    }
  }

  const reference = intent === "reference";
  return (
    <div className="dialog-layer edit-source-layer" role="presentation">
      <button
        aria-label="Close source location"
        className="dialog-backdrop"
        onClick={onClose}
        type="button"
      />
      <section
        aria-describedby="source-locator-description"
        aria-labelledby="source-locator-title"
        aria-modal="true"
        className="edit-source-dialog source-locator-dialog"
        onKeyDown={handleDialogKeyDown}
        ref={dialogRef}
        role="dialog"
      >
        <header>
          <span className="edit-source-symbol">
            <FileCode aria-hidden="true" size={22} weight="duotone" />
          </span>
          <div>
            <span>{reference ? "Repository reference" : "Indexed evidence"}</span>
            <h2 id="source-locator-title">{title || "Source location"}</h2>
          </div>
          <button
            aria-label="Close source location"
            className="icon-button"
            onClick={onClose}
            type="button"
          >
            <X aria-hidden="true" size={19} />
          </button>
        </header>

        <div className="edit-source-body">
          <p id="source-locator-description">
            {reference
              ? "This link points to another file in the same repository. Use the repository-relative path below to open it in your local checkout."
              : "This page is an indexed, read-only view. Use the repository-relative path below to inspect or edit the original in your local checkout."}
          </p>
          <div className="edit-source-path">
            <FileCode aria-hidden="true" size={19} />
            <code>{safeLocator}</code>
            <button
              className="secondary-button"
              onClick={() => copyLocator(safeLocator)}
              ref={copyButtonRef}
              type="button"
            >
              {copied ? <Check aria-hidden="true" size={16} /> : <Copy aria-hidden="true" size={16} />}
              {copied ? "Copied" : "Copy path"}
            </button>
          </div>
        </div>

        <footer>
          <span>
            {reference
              ? "This locator stays attached to the indexed evidence."
              : "Changes appear here after the source is synchronized again."}
          </span>
        </footer>
      </section>
    </div>
  );
}
