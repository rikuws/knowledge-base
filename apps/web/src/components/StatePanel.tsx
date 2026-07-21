import {
  ArrowClockwise,
  FileDashed,
  SpinnerGap,
  WarningCircle,
} from "@phosphor-icons/react";

export type StatePanelKind = "empty" | "error" | "loading";

export interface StatePanelProps {
  actionLabel?: string;
  description?: string;
  kind?: StatePanelKind;
  onAction?: () => void;
  title: string;
}

export function StatePanel({
  actionLabel = "Try again",
  description,
  kind = "empty",
  onAction,
  title,
}: StatePanelProps) {
  const Icon =
    kind === "loading"
      ? SpinnerGap
      : kind === "error"
        ? WarningCircle
        : FileDashed;
  return (
    <section
      aria-busy={kind === "loading" ? "true" : undefined}
      aria-live="polite"
      className={`state-panel ${kind}`}
      role={kind === "error" ? "alert" : "status"}
    >
      <span className={`state-panel-icon is-${kind}`}>
        <Icon
          aria-hidden="true"
          className={kind === "loading" ? "is-spinning" : ""}
          size={22}
        />
      </span>
      <div>
        <h1>{title}</h1>
        {description ? <p>{description}</p> : null}
        {onAction ? (
          <button className="secondary-button" onClick={onAction} type="button">
            <ArrowClockwise aria-hidden="true" size={17} />
            {actionLabel}
          </button>
        ) : null}
      </div>
    </section>
  );
}
