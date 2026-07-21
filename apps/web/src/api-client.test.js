import { describe, expect, it, vi } from "vitest";
import { KnowledgeApiClient } from "./api-client.js";

function response(body, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  };
}

describe("KnowledgeApiClient", () => {
  it("uses the agreed retrieval API and normalizes its contracts", async () => {
    const fetchImpl = vi.fn(async (url, options) => {
      if (url === "/api/bootstrap") {
        return response({
          workspace: { id: "acme", name: "Acme knowledge" },
          stats: {},
          recentDocuments: [],
          projects: [],
          sources: [],
          suggestedQuestions: [],
        });
      }
      if (url.startsWith("/api/documents?")) {
        return response({
          items: [{ id: "doc-1", title: "Runbook", kind: "markdown" }],
          total: 137,
        });
      }
      if (url === "/api/ask") {
        expect(JSON.parse(options.body)).toMatchObject({
          question: "How do we recover?",
          scope: { type: "workspace" },
        });
        return response({
          id: "answer-1",
          question: "How do we recover?",
          answerMarkdown: "Use the runbook. [1]",
          scope: { type: "workspace", label: "All knowledge" },
          citations: [{ id: "c1", title: "Runbook", excerpt: "Recovery steps" }],
        });
      }
      if (url === "/api/pages" && options.method === "GET") {
        return response({
          items: [
            {
              id: "page-1",
              title: "Recovery guide",
              question: "How do we recover?",
              scope: { type: "workspace", label: "All knowledge" },
              createdAt: "2026-07-19T10:00:00Z",
            },
          ],
        });
      }
      if (url === "/api/pages" && options.method === "POST") {
        expect(JSON.parse(options.body)).toMatchObject({
          question: "How do we recover?",
          scope: { type: "workspace" },
        });
        return response({
          id: "page-1",
          title: "Recovery guide",
          question: "How do we recover?",
          bodyMarkdown: "Use the runbook. [1]",
          scope: { type: "workspace", label: "All knowledge" },
          citations: [{ id: "c1", title: "Runbook", excerpt: "Recovery steps" }],
          createdAt: "2026-07-19T10:00:00Z",
        }, 201);
      }
      if (url === "/api/pages/page-1") {
        return response({
          id: "page-1",
          title: "Recovery guide",
          question: "How do we recover?",
          bodyMarkdown: "Use the runbook. [1]",
          scope: { type: "workspace", label: "All knowledge" },
          citations: [{ id: "c1", title: "Runbook", excerpt: "Recovery steps" }],
          createdAt: "2026-07-19T10:00:00Z",
        });
      }
      if (url === "/api/search") {
        expect(JSON.parse(options.body)).toMatchObject({
          query: "rollback deployment",
          filters: { projectIds: ["project-1"] },
        });
        return response({
          query: "rollback deployment",
          totalCandidates: 4,
          hits: [
            {
              chunkId: "code-1",
              documentId: "doc-code-1",
              sourceId: "repo-1",
              title: "Rollback.kt",
              excerpt: "fun rollbackDeployment()",
              contextualText: "File: Rollback.kt\n\nfun rollbackDeployment()",
              scores: { final: 0.91 },
              metadata: { documentKind: "CODE" },
            },
          ],
        });
      }
      if (url === "/api/answers/answer-1/feedback") return response({ accepted: true });
      if (url === "/api/sources/source-1/sync") {
        return response({
          source: {
            authority: "authoritative",
            health: "healthy",
            id: "source-1",
            kind: "repository",
            name: "Repo",
            status: "healthy",
          },
        });
      }
      throw new Error(`Unexpected request: ${url}`);
    });
    const client = new KnowledgeApiClient({ fetchImpl });

    const bootstrap = await client.bootstrap();
    const documents = await client.listDocuments({ kind: "markdown", limit: 20, offset: 40 });
    const answer = await client.ask({
      question: "How do we recover?",
      scope: { type: "workspace", label: "All knowledge" },
    });
    const search = await client.search({
      query: "rollback deployment",
      filters: { projectIds: ["project-1"] },
    });
    const pages = await client.listPages();
    const createdPage = await client.createPage({
      question: "How do we recover?",
      scope: { type: "workspace", label: "All knowledge" },
    });
    const page = await client.getPage("page-1");
    await client.sendFeedback("answer-1", { rating: "helpful" });
    const sync = await client.syncSource("source-1");

    expect(client.mode).toBe("live");
    expect(bootstrap.workspace.name).toBe("Acme knowledge");
    expect(documents.items[0]).toMatchObject({ title: "Runbook", kind: "markdown" });
    expect(documents.total).toBe(137);
    expect(answer.citations[0].number).toBe(1);
    expect(search.results[0]).toMatchObject({
      document: {
        id: "doc-code-1",
        kind: "code",
        sourceId: "repo-1",
        title: "Rollback.kt",
      },
      matchedFields: ["retrieval"],
      score: 0.91,
    });
    expect(pages.items[0]).toMatchObject({ id: "page-1", title: "Recovery guide" });
    expect(createdPage.bodyMarkdown).toBe("Use the runbook. [1]");
    expect(page.citations[0].number).toBe(1);
    expect(sync.source.health).toBe("healthy");
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/documents?kind=markdown&limit=20&offset=40",
      expect.objectContaining({ credentials: "same-origin", method: "GET" }),
    );
  });

  it("switches to an explicit local client when bootstrap is unavailable", async () => {
    const fallback = {
      bootstrap: vi.fn(async () => ({
        workspace: { id: "local", name: "Local" },
        runtime: { mode: "local-fallback", warning: "Read-only local evidence." },
      })),
    };
    const client = new KnowledgeApiClient({
      fetchImpl: async () => response({ message: "offline" }, 503),
      fallbackFactory: async () => fallback,
    });

    const bootstrap = await client.bootstrap();

    expect(client.mode).toBe("local-fallback");
    expect(bootstrap.runtime.warning).toContain("offline");
    expect(fallback.bootstrap).toHaveBeenCalledOnce();
  });

  it("invokes native-style fetch without rebinding its receiver", async () => {
    const fetchImpl = vi.fn(function fetchWithWebApiReceiverCheck(url) {
      if (this !== undefined) {
        throw new TypeError("Illegal invocation");
      }
      expect(url).toBe("/api/bootstrap");
      return Promise.resolve(response({
        workspace: { id: "live", name: "Live knowledge" },
        stats: {},
        recentDocuments: [],
        projects: [],
        sources: [],
        suggestedQuestions: [],
      }));
    });
    const client = new KnowledgeApiClient({ fetchImpl });

    const bootstrap = await client.bootstrap();

    expect(fetchImpl).toHaveBeenCalledOnce();
    expect(client.mode).toBe("live");
    expect(bootstrap.workspace.name).toBe("Live knowledge");
  });

  it("uses the managed source contracts and normalizes creation responses", async () => {
    const fetchImpl = vi.fn(async (url, options) => {
      if (url === "/api/sources/repository") {
        return response({
          source: {
            authority: "authoritative",
            health: "healthy",
            id: "repo-1",
            kind: "repository",
            name: "Product",
            status: "healthy",
          },
          syncRun: { id: "run-repo", status: "succeeded" },
        }, 202);
      }
      if (url === "/api/sources/slack") {
        return response({
          sources: [
            {
              source: {
                authority: "observed",
                health: "syncing",
                id: "slack-C1",
                kind: "slack",
                name: "engineering",
                status: "syncing",
              },
              syncRun: { id: "run-slack", status: "queued" },
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/confluence") {
        return response({
          sources: [
            {
              source: {
                authority: "authoritative",
                health: "degraded",
                id: "confluence-ENG",
                kind: "confluence",
                name: "Engineering",
                status: "degraded",
                lastErrorStage: "confluence_connector",
                lastErrorCode: "connector.http.rate_limit",
              },
              syncRun: {
                id: "run-confluence",
                status: "failed",
                error: "Unavailable",
                failureStage: "confluence_connector",
                failureCode: "connector.http.rate_limit",
              },
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/jira") {
        return response({
          sources: [
            {
              source: {
                authority: "authoritative",
                health: "syncing",
                id: "jira-ENG",
                kind: "jira",
                name: "Engineering Jira",
                status: "syncing",
              },
              syncRun: { id: "run-jira", status: "queued" },
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/slack-C1/access") {
        return response({
          id: "slack-C1",
          authority: "observed",
          health: "healthy",
          kind: "slack",
          name: "engineering",
          status: "healthy",
          permission: "Explicit source policy",
        });
      }
      if (url === "/api/sync-runs/run-slack") {
        return response({
          id: "run-slack",
          sourceId: "slack-C1",
          status: "running",
          startedAt: null,
          failureStage: "confluence_connector",
          failureCode: "connector.transport.timeout",
        });
      }
      throw new Error(`Unexpected request: ${url}`);
    });
    const client = new KnowledgeApiClient({ fetchImpl });
    const access = {
      users: ["user-1"],
      groups: ["engineering"],
      roles: ["on-call"],
      services: ["answer-agent"],
    };

    const repository = await client.createRepositorySource({
      name: "Product",
      root: "/srv/product",
      projectIds: ["project-1"],
      codeAllowGlobs: [],
      codeDenyGlobs: [],
      access,
    });
    const slack = await client.createSlackSources({
      workspaceId: "W1",
      workspaceName: "Acme",
      channelIds: ["C1"],
      tokenSecretReference: "SLACK_BOT_TOKEN",
      projectIds: ["project-1"],
      access,
    });
    const confluence = await client.createConfluenceSources({
      siteId: "acme",
      siteName: "Acme",
      baseUrl: "https://acme.atlassian.net",
      spaceKeys: ["ENG"],
      usernameSecretReference: "ATLASSIAN_USERNAME",
      apiTokenSecretReference: "ATLASSIAN_API_TOKEN",
      projectIds: [],
      access,
    });
    const jira = await client.createJiraSources({
      siteId: "acme",
      siteName: "Acme",
      baseUrl: "https://acme.atlassian.net",
      projectKeys: ["ENG"],
      usernameSecretReference: "ATLASSIAN_EMAIL",
      apiTokenSecretReference: "ATLASSIAN_API_TOKEN",
      projectIds: ["project-1"],
      access,
    });
    const updated = await client.updateSourceAccess("slack-C1", access);
    const syncRun = await client.getSyncRun("run-slack");

    expect(repository.source).toMatchObject({ id: "repo-1", health: "healthy" });
    expect(slack.sources[0]).toMatchObject({
      source: { id: "slack-C1", health: "syncing" },
      syncRun: { status: "queued" },
    });
    expect(confluence.sources[0]).toMatchObject({
      source: {
        id: "confluence-ENG",
        health: "degraded",
        lastErrorCode: "connector.http.rate_limit",
      },
      syncRun: {
        status: "failed",
        failureCode: "connector.http.rate_limit",
      },
    });
    expect(jira.sources[0]).toMatchObject({
      source: { id: "jira-ENG", kind: "jira", health: "syncing" },
      syncRun: { status: "queued" },
    });
    expect(updated).toMatchObject({
      id: "slack-C1",
      permission: "Explicit source policy",
    });
    expect(syncRun).toMatchObject({
      id: "run-slack",
      sourceId: "slack-C1",
      startedAt: null,
      status: "running",
      failureCode: "connector.transport.timeout",
    });
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/sources/slack",
      expect.objectContaining({
        method: "POST",
        body: expect.stringContaining('"tokenSecretReference":"SLACK_BOT_TOKEN"'),
      }),
    );
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/sources/slack-C1/access",
      expect.objectContaining({ method: "POST", body: JSON.stringify(access) }),
    );
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/sources/jira",
      expect.objectContaining({
        method: "POST",
        body: expect.stringContaining('"projectKeys":["ENG"]'),
      }),
    );
  });

  it("keeps managed source mutations unavailable in offline mode", async () => {
    const fallback = {
      bootstrap: vi.fn(async () => ({ runtime: { mode: "local-fallback" } })),
    };
    const client = new KnowledgeApiClient({
      fetchImpl: async () => response({ message: "offline" }, 503),
      fallbackFactory: async () => fallback,
    });
    await client.bootstrap();

    await expect(
      client.createRepositorySource({ name: "Nope", root: "/tmp/nope" }),
    ).rejects.toThrow("Offline mode is read-only");
  });
});
