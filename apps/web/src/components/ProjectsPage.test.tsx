// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { normalizeProject } from "../contracts";
import { ProjectPage, ProjectsPage } from "./ProjectsPage";

const project = normalizeProject({
  id: "payments",
  name: "Payments platform",
  summary: "Evidence for the **payments** platform.",
  status: "active",
  ownerName: "Platform team",
  targetDate: "2026-09-01T00:00:00Z",
  documentIds: ["rollback-guide"],
  sourceIds: ["payments-repository"],
  documents: [{
    id: "rollback-guide",
    title: "Rollback guide",
    summary: "How to recover a deployment.",
    kind: "markdown",
    authority: "authoritative",
  }],
});

describe("project navigation", () => {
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

  function buttonWithText(text: string) {
    const button = [...container.querySelectorAll("button")]
      .find((candidate) => candidate.textContent?.includes(text));
    if (!button) throw new Error(`Expected button containing ${text}`);
    return button;
  }

  it("keeps project-scoped questions and scope navigation explicit", async () => {
    const onAsk = vi.fn();
    const onOpenProject = vi.fn();
    await act(async () => root.render(
      <ProjectsPage onAsk={onAsk} onOpenProject={onOpenProject} projects={[project]} />,
    ));

    await act(async () => buttonWithText("Ask project").click());
    await act(async () => buttonWithText("Open scope").click());

    expect(onAsk).toHaveBeenCalledWith("What should I know about this project?", {
      type: "project",
      id: "payments",
      label: "Payments platform",
    });
    expect(onOpenProject).toHaveBeenCalledWith("payments");
    expect(container.textContent).toContain("1 documents");
  });

  it("opens only evidence attached to the selected project", async () => {
    const onBack = vi.fn();
    const onOpenDocument = vi.fn();
    await act(async () => root.render(
      <ProjectPage
        answerDetail="balanced"
        onAnswerDetailChange={() => {}}
        onAsk={() => {}}
        onBack={onBack}
        onOpenDocument={onOpenDocument}
        onScopeChange={() => {}}
        project={project}
        scopes={[{ type: "workspace", label: "All knowledge" }]}
      />,
    ));

    await act(async () => buttonWithText("Projects").click());
    await act(async () => buttonWithText("Rollback guide").click());

    expect(onBack).toHaveBeenCalledOnce();
    expect(onOpenDocument).toHaveBeenCalledWith("rollback-guide");
    expect(container.textContent).toContain("Included evidence");
  });

  it("shows an honest empty state instead of inventing a project", async () => {
    await act(async () => root.render(
      <ProjectsPage onAsk={() => {}} onOpenProject={() => {}} projects={[]} />,
    ));

    expect(container.textContent).toContain("No project scopes yet");
    expect(container.querySelectorAll(".project-card")).toHaveLength(0);
  });
});
