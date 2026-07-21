// @vitest-environment jsdom

import { StrictMode, act } from "react";
import { createRoot } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App.jsx";
import { KnowledgeApiClient } from "./api-client.js";
import { normalizeBootstrap } from "./contracts.js";

function liveBootstrap() {
  return normalizeBootstrap({
    workspace: {
      generatedAt: "2026-07-18T12:00:00Z",
      id: "workspace",
      name: "Live company knowledge",
      description: "Permission-aware engineering knowledge.",
      productName: "Knowledge",
    },
    documents: [],
    recentDocuments: [],
    featuredDocuments: [],
    projects: [],
    sources: [],
    suggestedQuestions: [],
    stats: {},
    runtime: {
      mode: "live",
      principalContextRevision: "context-a",
      sourceManagement: "denied",
    },
  });
}

describe("App live bootstrap", () => {
  let container;
  let root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(() => ({ matches: true }));
    window.scrollTo = vi.fn();
    window.history.replaceState({}, "", "/");
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    window.history.replaceState({}, "", "/");
    delete globalThis.IS_REACT_ACT_ENVIRONMENT;
  });

  it("starts one live request after the StrictMode development remount", async () => {
    const bootstrap = liveBootstrap();
    const fetchImpl = vi.fn(async (url) => ({
      json: async () => {
        if (url === "/api/bootstrap") return bootstrap;
        if (url === "/api/projects") return { items: [] };
        if (url === "/api/documents?limit=500") return { items: [] };
        throw new Error(`Unexpected request: ${url}`);
      },
      ok: true,
      status: 200,
    }));
    const client = new KnowledgeApiClient({ fetchImpl });

    await act(async () => {
      root.render(
        <StrictMode>
          <App client={client} />
        </StrictMode>,
      );
      await new Promise((resolve) => setTimeout(resolve, 0));
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(fetchImpl.mock.calls.filter(([url]) => url === "/api/bootstrap")).toHaveLength(1);
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/bootstrap",
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(client.mode).toBe("live");
    expect(container.textContent).toContain("Live company knowledge");
    expect(container.textContent).not.toContain("Local evidence mode");
  });

  it("keeps a deferred live bootstrap alive across router and root rerenders", async () => {
    const bootstrap = liveBootstrap();
    let resolveBootstrap;
    let bootstrapSignal;
    const fetchImpl = vi.fn((url, options) => {
      if (url === "/api/bootstrap") {
        bootstrapSignal = options.signal;
        return new Promise((resolve) => {
          resolveBootstrap = () => resolve({
            json: async () => bootstrap,
            ok: true,
            status: 200,
          });
        });
      }
      return Promise.resolve({
        json: async () => ({ items: [] }),
        ok: true,
        status: 200,
      });
    });
    const client = new KnowledgeApiClient({ fetchImpl });
    const application = (
      <StrictMode>
        <App client={client} />
      </StrictMode>
    );

    await act(async () => {
      root.render(application);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });
    expect(fetchImpl.mock.calls.filter(([url]) => url === "/api/bootstrap")).toHaveLength(1);
    expect(bootstrapSignal.aborted).toBe(false);

    await act(async () => {
      window.history.pushState({}, "", "/browse");
      window.dispatchEvent(new PopStateEvent("popstate"));
      root.render(application);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(fetchImpl.mock.calls.filter(([url]) => url === "/api/bootstrap")).toHaveLength(1);
    expect(bootstrapSignal.aborted).toBe(false);

    await act(async () => {
      resolveBootstrap();
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.mode).toBe("live");
    expect(bootstrapSignal.aborted).toBe(false);
    expect(container.textContent).toContain("Knowledge");
    expect(container.textContent).not.toContain("Local evidence mode");
  });
});
