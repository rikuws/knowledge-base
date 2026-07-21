// @vitest-environment jsdom

import { act } from "react";
import { createRoot } from "react-dom/client";
import type { Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { KnowledgeApiClient } from "./api-client";
import type { KnowledgeClient } from "./api-client";
import { normalizeBootstrap, normalizeSource } from "./contracts";
import type { KnowledgeSource, KnowledgeSyncRun } from "./contracts";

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

function bootstrap(sources: KnowledgeSource[] = []) {
  return normalizeBootstrap({
    workspace: { id: "workspace", name: "Company knowledge" },
    documents: [],
    recentDocuments: [],
    projects: [],
    sources,
    suggestedQuestions: [],
    stats: {},
    runtime: {
      mode: "live",
      principalContextRevision: "context-a",
      sourceManagement: "allowed",
    },
  });
}

function updateField(container: ParentNode, name: string, value: string) {
  const field = container.querySelector<HTMLInputElement | HTMLTextAreaElement>(
    `[name="${name}"]`,
  );
  if (!field) throw new Error(`Expected the ${name} field.`);
  const prototype = field instanceof HTMLTextAreaElement
    ? HTMLTextAreaElement.prototype
    : HTMLInputElement.prototype;
  const setValue = Object.getOwnPropertyDescriptor(prototype, "value")?.set;
  if (!setValue) throw new Error(`Expected a value setter for ${name}.`);
  setValue.call(field, value);
  field.dispatchEvent(new Event("input", { bubbles: true }));
}

function deferred<T>() {
  let resolve: (value: T | PromiseLike<T>) => void = () => {
    throw new Error("Deferred promise was not initialized.");
  };
  let reject: (reason?: unknown) => void = () => {
    throw new Error("Deferred promise was not initialized.");
  };
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, reject, resolve };
}

type SyncRunFixture = Pick<KnowledgeSyncRun, "id" | "sourceId" | "status">
  & Partial<Omit<KnowledgeSyncRun, "id" | "sourceId" | "status">>;

function syncRun({ id, sourceId, status, ...overrides }: SyncRunFixture): KnowledgeSyncRun {
  return {
    id,
    sourceId,
    status,
    mode: "incremental",
    createdAt: "2026-07-20T08:00:00Z",
    documentsSeen: 0,
    chunksWritten: 0,
    warnings: [],
    ...overrides,
  };
}

describe("App source management", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    globalThis.IS_REACT_ACT_ENVIRONMENT = true;
    window.matchMedia = vi.fn(matchMedia);
    window.scrollTo = vi.fn();
    window.history.replaceState({}, "", "/sources");
    container = document.createElement("div");
    document.body.append(container);
    root = createRoot(container);
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    window.history.replaceState({}, "", "/");
    vi.useRealTimers();
    Reflect.deleteProperty(globalThis, "IS_REACT_ACT_ENVIRONMENT");
  });

  it("dispatches Jira creation through the managed multi-source API", async () => {
    const jiraSource = normalizeSource({
      authority: "authoritative",
      health: "healthy",
      id: "jira:acme:project:10001",
      kind: "jira",
      name: "Acme / Engineering",
      status: "healthy",
    });
    const refreshed = bootstrap([jiraSource]);
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      createJiraSources: vi.fn(async () => ({
        sources: [
          {
            source: jiraSource,
            syncRun: syncRun({
              id: "run-jira",
              sourceId: jiraSource.id,
              status: "succeeded",
            }),
          },
        ],
      })),
      listDocuments: vi.fn(async () => ({ items: [], total: 0 })),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
      listProjects: vi.fn(async () => ({ items: [], total: 0 })),
      refreshBootstrap: vi.fn(async () => refreshed),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => root.render(<App client={client} initialBootstrap={bootstrap()} />));
    const connectButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Connect source"),
    );
    if (!connectButton) throw new Error("Expected the Connect source button.");
    await act(async () => connectButton.click());

    const sourceType = container.querySelector<HTMLSelectElement>('[name="sourceType"]');
    if (!sourceType) throw new Error("Expected the source type field.");
    await act(async () => {
      sourceType.value = "jira";
      sourceType.dispatchEvent(new Event("change", { bubbles: true }));
    });
    await act(async () => {
      updateField(container, "siteId", "acme");
      updateField(container, "siteName", "Acme");
      updateField(container, "baseUrl", "https://acme.atlassian.net");
      updateField(container, "jiraProjectKeys", "ENG\nOPS");
      updateField(container, "usernameSecretReference", "ATLASSIAN_EMAIL");
      updateField(container, "apiTokenSecretReference", "ATLASSIAN_API_TOKEN");
      updateField(container, "accessGroups", "engineering");
    });

    const form = container.querySelector<HTMLFormElement>(".connect-source-dialog form");
    if (!form) throw new Error("Expected the source connection form.");
    await act(async () => {
      form.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
      await new Promise((resolve) => setTimeout(resolve, 0));
      await new Promise((resolve) => setTimeout(resolve, 0));
    });

    expect(client.createJiraSources).toHaveBeenCalledWith(
      {
        siteId: "acme",
        siteName: "Acme",
        baseUrl: "https://acme.atlassian.net",
        projectKeys: ["ENG", "OPS"],
        usernameSecretReference: "ATLASSIAN_EMAIL",
        apiTokenSecretReference: "ATLASSIAN_API_TOKEN",
        projectIds: [],
        access: {
          users: [],
          groups: ["engineering"],
          roles: [],
          services: [],
        },
      },
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(container.textContent).toContain("Acme / Engineering");
    expect(container.querySelector(".connect-source-dialog")).toBeNull();
  });

  it("keeps a queued source disabled after the start request completes", async () => {
    const source = normalizeSource({
      authority: "authoritative",
      health: "healthy",
      id: "confluence:acme:space:ENG",
      kind: "confluence",
      name: "Engineering Confluence",
      status: "healthy",
    });
    const syncingSource: KnowledgeSource = {
      ...source,
      health: "syncing",
      status: "syncing",
    };
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      syncSource: vi.fn(async () => ({
        source: syncingSource,
        syncRun: syncRun({
          id: "run-confluence",
          sourceId: source.id,
          status: "queued",
        }),
      })),
      getSyncRun: vi.fn(async () => syncRun({
        id: "run-confluence",
        sourceId: source.id,
        status: "running",
      })),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => root.render(
      <App client={client} initialBootstrap={bootstrap([source])} />,
    ));
    const syncButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Sync now"),
    );
    if (!syncButton) throw new Error("Expected the Sync now button.");

    await act(async () => {
      syncButton.click();
      await Promise.resolve();
      await Promise.resolve();
    });

    const queuedButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Queued"),
    );
    if (!queuedButton) throw new Error("Expected the queued sync button.");
    expect(queuedButton.disabled).toBe(true);
    queuedButton.click();
    expect(client.syncSource).toHaveBeenCalledOnce();
  });

  it("replaces an older source poll without letting its result overwrite the new run", async () => {
    vi.useFakeTimers();
    const source = normalizeSource({
      authority: "authoritative",
      health: "healthy",
      id: "confluence:acme:space:ENG",
      kind: "confluence",
      name: "Engineering Confluence",
      status: "healthy",
    });
    const syncingSource: KnowledgeSource = {
      ...source,
      health: "syncing",
      status: "syncing",
    };
    const firstPoll = deferred<KnowledgeSyncRun>();
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      syncSource: vi
        .fn<KnowledgeClient["syncSource"]>()
        .mockResolvedValueOnce({
          source: syncingSource,
          syncRun: syncRun({
            id: "run-old",
            sourceId: source.id,
            status: "queued",
            createdAt: "2026-07-20T08:00:00Z",
          }),
        })
        .mockResolvedValueOnce({
          source: syncingSource,
          syncRun: syncRun({
            id: "run-new",
            sourceId: source.id,
            status: "queued",
            createdAt: "2026-07-20T08:05:00Z",
          }),
        }),
      getSyncRun: vi.fn<KnowledgeClient["getSyncRun"]>((runId) => runId === "run-old"
        ? firstPoll.promise
        : Promise.resolve(syncRun({
          id: runId,
          sourceId: source.id,
          status: "running",
          createdAt: "2026-07-20T08:05:00Z",
        }))),
      createJiraSources: vi.fn(async () => ({
        sources: [{
          source: syncingSource,
          syncRun: syncRun({
            id: "run-delayed",
            sourceId: source.id,
            status: "queued",
            createdAt: "2026-07-20T08:01:00Z",
          }),
        }],
      })),
      listDocuments: vi.fn(async () => ({ items: [], total: 0 })),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
      listProjects: vi.fn(async () => ({ items: [], total: 0 })),
      refreshBootstrap: vi.fn(async () => bootstrap([source])),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => root.render(
      <App client={client} initialBootstrap={bootstrap([source])} />,
    ));
    const initialSync = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Sync now"),
    );
    if (!initialSync) throw new Error("Expected the initial Sync now button.");
    await act(async () => {
      initialSync.click();
      await Promise.resolve();
      await Promise.resolve();
    });
    await act(async () => vi.advanceTimersByTimeAsync(2_500));
    expect(client.getSyncRun.mock.calls.map(([runId]) => runId)).toEqual(["run-old"]);

    await act(async () => {
      window.dispatchEvent(new Event("focus"));
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
    });
    const nextSync = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Sync now"),
    );
    if (!nextSync) throw new Error("Expected the replacement Sync now button.");
    await act(async () => {
      nextSync.click();
      await Promise.resolve();
      await Promise.resolve();
    });
    await act(async () => vi.advanceTimersByTimeAsync(2_500));

    await act(async () => {
      firstPoll.resolve(syncRun({
        id: "run-old",
        sourceId: source.id,
        status: "failed",
        failureCode: "connector.http.rate_limit",
        createdAt: "2026-07-20T08:00:00Z",
      }));
      await Promise.resolve();
    });

    expect(client.getSyncRun.mock.calls.map(([runId]) => runId)).toContain("run-new");
    const runningButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Syncing"),
    );
    if (!runningButton) throw new Error("Expected the running sync button.");
    expect(runningButton.disabled).toBe(true);
    expect(container.textContent).not.toContain("rate-limited this sync");

    const connectButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Connect source"),
    );
    if (!connectButton) throw new Error("Expected the Connect source button.");
    await act(async () => connectButton.click());
    const sourceType = container.querySelector<HTMLSelectElement>('[name="sourceType"]');
    if (!sourceType) throw new Error("Expected the source type field.");
    await act(async () => {
      sourceType.value = "jira";
      sourceType.dispatchEvent(new Event("change", { bubbles: true }));
    });
    await act(async () => {
      updateField(container, "siteId", "acme");
      updateField(container, "siteName", "Acme");
      updateField(container, "baseUrl", "https://acme.atlassian.net");
      updateField(container, "jiraProjectKeys", "ENG");
      updateField(container, "usernameSecretReference", "ATLASSIAN_EMAIL");
      updateField(container, "apiTokenSecretReference", "ATLASSIAN_API_TOKEN");
    });
    await act(async () => {
      const form = container.querySelector<HTMLFormElement>(".connect-source-dialog form");
      if (!form) throw new Error("Expected the source connection form.");
      form.dispatchEvent(
        new Event("submit", { bubbles: true, cancelable: true }),
      );
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
    });

    expect(client.createJiraSources).toHaveBeenCalledOnce();
    expect(client.getSyncRun.mock.calls.map(([runId]) => runId)).not.toContain("run-delayed");
    expect(container.querySelector(".source-state")?.textContent).toContain("Running");
  });

  it("continues polling an active synchronization beyond the former fifteen minute cap", async () => {
    vi.useFakeTimers();
    const source = normalizeSource({
      authority: "authoritative",
      health: "healthy",
      id: "confluence:acme:space:OPS",
      kind: "confluence",
      name: "Operations Confluence",
      status: "healthy",
    });
    const syncingSource: KnowledgeSource = {
      ...source,
      health: "syncing",
      status: "syncing",
    };
    const client = Object.assign(new KnowledgeApiClient(), {
      mode: "live",
      syncSource: vi.fn(async () => ({
        source: syncingSource,
        syncRun: syncRun({ id: "run-long", sourceId: source.id, status: "queued" }),
      })),
      getSyncRun: vi.fn(async () => syncRun({
        id: "run-long",
        sourceId: source.id,
        status: "running",
      })),
      listPages: vi.fn(async () => ({ items: [], total: 0 })),
    } satisfies Partial<KnowledgeClient>);

    await act(async () => root.render(
      <App client={client} initialBootstrap={bootstrap([source])} />,
    ));
    const syncButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Sync now"),
    );
    if (!syncButton) throw new Error("Expected the Sync now button.");
    await act(async () => {
      syncButton.click();
      await Promise.resolve();
      await Promise.resolve();
    });
    await act(async () => vi.advanceTimersByTimeAsync(16 * 60 * 1_000));

    expect(client.getSyncRun.mock.calls.length).toBeGreaterThan(360);
    const runningButton = [...container.querySelectorAll("button")].find(
      (button) => button.textContent.includes("Syncing"),
    );
    if (!runningButton) throw new Error("Expected the running sync button.");
    expect(runningButton.disabled).toBe(true);
  });
});
