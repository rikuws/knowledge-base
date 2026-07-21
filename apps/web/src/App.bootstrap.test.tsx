// @vitest-environment jsdom

import { StrictMode, act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { KnowledgeApiClient } from "./api-client";
import { normalizeBootstrap } from "./contracts";

function matchMedia(query: string): MediaQueryList {
  return {
    matches: true,
    media: query,
    onchange: null,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    dispatchEvent: vi.fn(() => true),
  };
}

function jsonResponse(body: unknown): Response {
  return new Response(JSON.stringify(body), {
    headers: { "Content-Type": "application/json" },
    status: 200,
  });
}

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
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(matchMedia);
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
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  it("starts one live request after the StrictMode development remount", async () => {
    const bootstrap = liveBootstrap();
    const fetchImpl = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url === "/api/bootstrap") return jsonResponse(bootstrap);
      if (url === "/api/projects") return jsonResponse({ items: [] });
      if (url === "/api/documents?limit=500") return jsonResponse({ items: [] });
      if (url === "/api/pages") return jsonResponse({ items: [] });
      throw new Error(`Unexpected request: ${url}`);
    });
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
    let resolveBootstrap: (() => void) | undefined;
    let bootstrapSignal: AbortSignal | undefined;
    const fetchImpl = vi.fn((input: RequestInfo | URL, options?: RequestInit) => {
      const url = String(input);
      if (url === "/api/bootstrap") {
        bootstrapSignal = options?.signal ?? undefined;
        return new Promise<Response>((resolve) => {
          resolveBootstrap = () => resolve(jsonResponse(bootstrap));
        });
      }
      return Promise.resolve(jsonResponse({ items: [] }));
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
    expect(bootstrapSignal?.aborted).toBe(false);

    await act(async () => {
      window.history.pushState({}, "", "/browse");
      window.dispatchEvent(new PopStateEvent("popstate"));
      root.render(application);
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(fetchImpl.mock.calls.filter(([url]) => url === "/api/bootstrap")).toHaveLength(1);
    expect(bootstrapSignal?.aborted).toBe(false);

    await act(async () => {
      if (!resolveBootstrap) throw new Error("Expected a deferred bootstrap resolver.");
      resolveBootstrap();
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.mode).toBe("live");
    expect(bootstrapSignal?.aborted).toBe(false);
    expect(container.textContent).toContain("Knowledge");
    expect(container.textContent).not.toContain("Local evidence mode");
  });
});
