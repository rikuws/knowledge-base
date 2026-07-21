import {
  FolderSimple,
  GearSix,
  BookOpenText,
  MagnifyingGlass,
  Sparkle,
  WarningCircle,
  X,
} from "@phosphor-icons/react";
import { useEffect, useRef } from "react";
import { ProductMark } from "./ProductMark.jsx";

export function Sidebar({
  activeSection,
  brand,
  hasProjects = false,
  isOpen,
  onClose,
  onNavigate,
  runtimeMode,
  sourcesNeedReview = false,
  workspaceName,
}) {
  const sidebarRef = useRef(null);

  useEffect(() => {
    if (!isOpen) return undefined;
    const previousFocus = document.activeElement;
    const previousOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    const sidebar = sidebarRef.current;
    const focusable = Array.from(
      sidebar?.querySelectorAll(
        'button:not([disabled]), a[href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
      ) ?? [],
    );
    focusable[0]?.focus();

    function handleKeydown(event) {
      if (event.key === "Escape") {
        event.preventDefault();
        onClose();
        return;
      }
      if (event.key !== "Tab" || focusable.length === 0) return;
      const first = focusable[0];
      const last = focusable.at(-1);
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    }

    document.addEventListener("keydown", handleKeydown);
    return () => {
      document.body.style.overflow = previousOverflow;
      document.removeEventListener("keydown", handleKeydown);
      if (previousFocus?.isConnected && typeof previousFocus.focus === "function") {
        previousFocus.focus();
      }
    };
  }, [isOpen, onClose]);

  const navigation = [
    { id: "ask", label: "Ask", icon: Sparkle },
    { id: "pages", label: "Pages", icon: BookOpenText },
    { id: "browse", label: "Browse", icon: MagnifyingGlass },
    ...(hasProjects ? [{ id: "projects", label: "Projects", icon: FolderSimple }] : []),
  ];

  return (
    <>
      {isOpen ? (
        <button
          aria-label="Close navigation"
          className="sidebar-scrim is-visible"
          onClick={onClose}
          type="button"
        />
      ) : null}
      <aside
        aria-label={isOpen ? "Workspace navigation" : undefined}
        aria-modal={isOpen ? "true" : undefined}
        className={`sidebar lean-sidebar ${isOpen ? "is-open" : ""}`}
        ref={sidebarRef}
        role={isOpen ? "dialog" : undefined}
      >
        <div className="brand-row">
          <span className="brand-mark">
            <ProductMark logoSrc={brand.logoSrc} />
          </span>
          <span className="brand-name">
            <strong>{brand.title}</strong>
            {brand.showWorkspaceName ? <small>{workspaceName}</small> : null}
          </span>
          <button
            aria-label="Close navigation"
            className="icon-button sidebar-close"
            onClick={onClose}
            type="button"
          >
            <X aria-hidden="true" size={19} />
          </button>
        </div>

        <div className="sidebar-scroll">
          <nav aria-label="Workspace navigation" className="primary-nav">
            {navigation.map(({ id, icon: Icon, label }) => (
              <button
                aria-current={activeSection === id ? "page" : undefined}
                className={`nav-item ${activeSection === id ? "is-active" : ""}`}
                key={id}
                onClick={() => {
                  onNavigate(id);
                  onClose();
                }}
                type="button"
              >
                <Icon aria-hidden="true" size={20} weight={activeSection === id ? "fill" : "regular"} />
                <span>{label}</span>
              </button>
            ))}
          </nav>
        </div>

        <button
          aria-current={activeSection === "sources" ? "page" : undefined}
          className={`sidebar-utility ${activeSection === "sources" ? "is-active" : ""}`}
          onClick={() => {
            onNavigate("sources");
            onClose();
          }}
          type="button"
        >
          {sourcesNeedReview || runtimeMode !== "live" ? (
            <WarningCircle aria-hidden="true" size={19} />
          ) : (
            <GearSix aria-hidden="true" size={19} />
          )}
          <span>
            <strong>Admin</strong>
            <small>
              {runtimeMode !== "live"
                ? "Service offline"
                : sourcesNeedReview
                  ? "Sources need attention"
                  : "Sources and settings"}
            </small>
          </span>
        </button>
      </aside>
    </>
  );
}
