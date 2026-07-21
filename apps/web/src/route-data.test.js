import { describe, expect, it, vi } from "vitest";
import { loadPermissionBearingRoute } from "./route-data.js";

describe("permission-bearing route data", () => {
  it("rechecks the API every time a document, project, answer, or page route loads", async () => {
    const client = {
      getDocument: vi.fn(async () => ({ document: { id: "doc-1" } })),
      getProject: vi.fn(async () => ({ id: "project-1" })),
      getAnswer: vi.fn(async () => ({ id: "answer-1" })),
      getPage: vi.fn(async () => ({ id: "page-1" })),
    };
    const routes = [
      { name: "document", id: "doc-1" },
      { name: "project", id: "project-1" },
      { name: "answer", id: "answer-1" },
      { name: "page", id: "page-1" },
    ];

    for (const route of routes) {
      await loadPermissionBearingRoute(client, route);
      await loadPermissionBearingRoute(client, route);
    }

    expect(client.getDocument).toHaveBeenCalledTimes(2);
    expect(client.getProject).toHaveBeenCalledTimes(2);
    expect(client.getAnswer).toHaveBeenCalledTimes(2);
    expect(client.getPage).toHaveBeenCalledTimes(2);
  });
});
