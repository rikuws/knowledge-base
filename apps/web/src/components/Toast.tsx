import { CheckCircle, WarningCircle } from "@phosphor-icons/react";

export type ToastTone = "error" | "success" | "warning";

export interface ToastProps {
  message: string;
  tone?: ToastTone;
}

export function Toast({ message, tone = "success" }: ToastProps) {
  const isError = tone === "error" || tone === "warning";
  return (
    <div
      aria-live={isError ? "assertive" : "polite"}
      className={`toast is-${tone} ${message ? "is-visible" : ""}`}
      role={isError ? "alert" : "status"}
    >
      {isError ? (
        <WarningCircle aria-hidden="true" size={18} />
      ) : (
        <CheckCircle aria-hidden="true" size={18} weight="fill" />
      )}
      <span>{message}</span>
    </div>
  );
}
