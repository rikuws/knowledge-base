import {
  CheckCircle,
  MagnifyingGlass,
  SidebarSimple,
  WarningCircle,
} from "@phosphor-icons/react";

export type TopBarStatus =
  | "Knowledge current"
  | "Service offline"
  | "Sources need attention";

export interface TopBarProps {
  onOpenAdmin: () => void;
  onOpenNavigation: () => void;
  onOpenSearch: () => void;
  status: TopBarStatus;
}

export function TopBar({
  onOpenAdmin,
  onOpenNavigation,
  onOpenSearch,
  status,
}: TopBarProps) {
  const needsReview = status !== "Knowledge current";
  return (
    <header className="topbar lean-topbar">
      <button
        aria-label="Open navigation"
        className="icon-button mobile-nav-trigger"
        onClick={onOpenNavigation}
        type="button"
      >
        <SidebarSimple aria-hidden="true" size={21} />
      </button>

      <button className="search-trigger" onClick={onOpenSearch} type="button">
        <MagnifyingGlass aria-hidden="true" size={20} />
        <span>Search knowledge…</span>
        <kbd>⌘ K</kbd>
      </button>

      <button
        aria-label={`${status}. Open source administration.`}
        className={`topbar-source-status ${needsReview ? "needs-review" : ""}`}
        onClick={onOpenAdmin}
        title="Open source administration"
        type="button"
      >
        {needsReview ? (
          <WarningCircle aria-hidden="true" size={16} />
        ) : (
          <CheckCircle aria-hidden="true" size={16} weight="fill" />
        )}
        <span>{status}</span>
      </button>
    </header>
  );
}
