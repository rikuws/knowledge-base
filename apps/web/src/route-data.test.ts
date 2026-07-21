import { describe, expect, it, vi } from "vitest";
import type { DocumentDetailResponse } from "./api-client";
import type {
  KnowledgeAnswer,
  KnowledgeDocument,
  KnowledgePage,
  KnowledgeProject,
} from "./contracts";
import { loadPermissionBearingRoute } from "./route-data";

const document = {
  id: "doc-1",
  title: "Document",
  kind: "markdown",
  summary: "Document summary",
  bodyMarkdown: "# Document",
  authority: "authoritative",
  freshness: { status: "current", label: "Current" },
  sourceId: "source-1",
  tags: [],
  relatedIds: [],
} satisfies KnowledgeDocument;
const documentDetail = {
  document,
  related: [],
} satisfies DocumentDetailResponse;
const project = {
  id: "project-1",
  name: "Project",
  summary: "Project summary",
  status: "active",
  documentIds: [],
  sourceIds: [],
  documents: [],
} satisfies KnowledgeProject;
const answer = {
  id: "answer-1",
  question: "What changed?",
  answerMarkdown: "Nothing changed.",
  insufficientEvidence: true,
  scope: { type: "workspace", label: "All knowledge" },
  citations: [],
  followUps: [],
  createdAt: "2026-07-21T08:00:00Z",
  detail: "balanced",
  confidence: 1,
  warnings: [],
} satisfies KnowledgeAnswer;
const page = {
  id: "page-1",
  title: "Page",
  question: "What changed?",
  scope: { type: "workspace", label: "All knowledge" },
  createdAt: "2026-07-21T08:00:00Z",
  bodyMarkdown: "Nothing changed.",
  insufficientEvidence: true,
  citations: [],
  confidence: 1,
  warnings: [],
  detail: "balanced",
} satisfies KnowledgePage;

describe("permission-bearing route data", () => {
  it("rechecks the API every time a document, project, answer, or page route loads", async () => {
    const client = {
      getDocument: vi.fn(async () => documentDetail),
      getProject: vi.fn(async () => project),
      getAnswer: vi.fn(async () => answer),
      getPage: vi.fn(async () => page),
    };
    const routeLoads = [
      () => loadPermissionBearingRoute(client, { name: "document", id: "doc-1" }),
      () => loadPermissionBearingRoute(client, { name: "project", id: "project-1" }),
      () => loadPermissionBearingRoute(client, { name: "answer", id: "answer-1" }),
      () => loadPermissionBearingRoute(client, { name: "page", id: "page-1" }),
    ];

    for (const loadRoute of routeLoads) {
      await loadRoute();
      await loadRoute();
    }

    expect(client.getDocument).toHaveBeenCalledTimes(2);
    expect(client.getProject).toHaveBeenCalledTimes(2);
    expect(client.getAnswer).toHaveBeenCalledTimes(2);
    expect(client.getPage).toHaveBeenCalledTimes(2);
  });
});
