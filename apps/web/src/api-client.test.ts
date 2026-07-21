import { describe, expect, it, vi } from "vitest";
import { KnowledgeApiClient } from "./api-client";
import {
  KnowledgeContractError,
  type Authority,
  type KnowledgeCitation,
  type KnowledgeSource,
  type KnowledgeSyncRun,
  type SourceKind,
  type SourceStatus,
  type SyncRunStatus,
} from "./contracts";
import { createOfflineBootstrap, LocalKnowledgeClient } from "./local-knowledge-client";

function response(body: unknown, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  };
}

const canonicalCitation = {
  id: "c1",
  number: 1,
  title: "Runbook",
  excerpt: "Recovery steps",
  locator: "repository/docs/recovery.md#steps",
  documentId: "doc-1",
  sourceId: "source-1",
  authority: "authoritative",
  freshness: { status: "current", label: "Current" },
} satisfies KnowledgeCitation;

interface SourceDtoOptions {
  id: string;
  name: string;
  kind: SourceKind;
  status: SourceStatus;
  authority: Authority;
  lastErrorStage?: string;
  lastErrorCode?: string;
}

function sourceDto({
  id,
  name,
  kind,
  status,
  authority,
  lastErrorStage,
  lastErrorCode,
}: SourceDtoOptions): KnowledgeSource {
  return {
    id,
    name,
    kind,
    description: `${name} knowledge source`,
    status,
    health: status,
    permission: "Explicit source policy",
    documentCount: 0,
    authority,
    ...(lastErrorStage ? { lastErrorStage } : {}),
    ...(lastErrorCode ? { lastErrorCode } : {}),
  };
}

interface SyncRunDtoOptions {
  id: string;
  sourceId: string;
  status: SyncRunStatus;
  startedAt?: string | null;
  finishedAt?: string | null;
  error?: string;
  failureStage?: string;
  failureCode?: string;
}

function syncRunDto({
  id,
  sourceId,
  status,
  startedAt,
  finishedAt,
  error,
  failureStage,
  failureCode,
}: SyncRunDtoOptions): KnowledgeSyncRun {
  return {
    id,
    sourceId,
    status,
    mode: "incremental",
    createdAt: "2026-07-21T08:00:00Z",
    documentsSeen: 0,
    chunksWritten: 0,
    warnings: [],
    ...(startedAt !== undefined ? { startedAt } : {}),
    ...(finishedAt !== undefined ? { finishedAt } : {}),
    ...(error ? { error } : {}),
    ...(failureStage ? { failureStage } : {}),
    ...(failureCode ? { failureCode } : {}),
  };
}

describe("KnowledgeApiClient", () => {
  it("uses the agreed retrieval API and normalizes its contracts", async () => {
    const fetchImpl = vi.fn(async (url: string, options: RequestInit) => {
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
        expect(JSON.parse(String(options.body))).toMatchObject({
          question: "How do we recover?",
          scope: { type: "workspace" },
        });
        return response({
          id: "answer-1",
          question: "How do we recover?",
          answerMarkdown: "Use the runbook. [1]",
          insufficientEvidence: false,
          scope: { type: "workspace", label: "All knowledge" },
          citations: [canonicalCitation],
          followUps: [],
          createdAt: "2026-07-21T08:00:00Z",
          confidence: 0.9,
          warnings: [],
          detail: "balanced",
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
        expect(JSON.parse(String(options.body))).toMatchObject({
          question: "How do we recover?",
          scope: { type: "workspace" },
        });
        return response({
          id: "page-1",
          title: "Recovery guide",
          question: "How do we recover?",
          bodyMarkdown: "Use the runbook. [1]",
          scope: { type: "workspace", label: "All knowledge" },
          citations: [canonicalCitation],
          createdAt: "2026-07-19T10:00:00Z",
          confidence: 0.9,
          warnings: [],
          insufficientEvidence: false,
          detail: "balanced",
        }, 201);
      }
      if (url === "/api/pages/page-1") {
        return response({
          id: "page-1",
          title: "Recovery guide",
          question: "How do we recover?",
          bodyMarkdown: "Use the runbook. [1]",
          scope: { type: "workspace", label: "All knowledge" },
          citations: [canonicalCitation],
          createdAt: "2026-07-19T10:00:00Z",
          confidence: 0.9,
          warnings: [],
          insufficientEvidence: false,
          detail: "balanced",
        });
      }
      if (url === "/api/search") {
        expect(JSON.parse(String(options.body))).toMatchObject({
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
          source: sourceDto({
            authority: "authoritative",
            id: "source-1",
            kind: "repository",
            name: "Repo",
            status: "healthy",
          }),
          syncRun: syncRunDto({
            id: "run-source-1",
            sourceId: "source-1",
            status: "queued",
          }),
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
    const answerCitation = answer.citations[0];
    if (!answerCitation) throw new Error("Expected a normalized answer citation");
    expect(answerCitation.number).toBe(1);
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
    const pageCitation = page.citations[0];
    if (!pageCitation) throw new Error("Expected a normalized page citation");
    expect(pageCitation.number).toBe(1);
    expect(sync.source.health).toBe("healthy");
    expect(fetchImpl).toHaveBeenCalledWith(
      "/api/documents?kind=markdown&limit=20&offset=40",
      expect.objectContaining({ credentials: "same-origin", method: "GET" }),
    );
  });

  it("serializes correlated workspace and scoped document filters", async () => {
    const fetchImpl = vi.fn(async () => response({ items: [], total: 0 }));
    const client = new KnowledgeApiClient({ fetchImpl });

    await client.listDocuments({ scopeType: "workspace", limit: 25 });
    await client.listDocuments({ scopeType: "project", scopeId: "payments" });

    expect(fetchImpl).toHaveBeenNthCalledWith(
      1,
      "/api/documents?scopeType=workspace&limit=25",
      expect.objectContaining({ method: "GET" }),
    );
    expect(fetchImpl).toHaveBeenNthCalledWith(
      2,
      "/api/documents?scopeType=project&scopeId=payments",
      expect.objectContaining({ method: "GET" }),
    );
  });

  it("switches to an explicit local client when bootstrap is unavailable", async () => {
    const fallback = new LocalKnowledgeClient(
      createOfflineBootstrap("Read-only local evidence."),
    );
    const fallbackBootstrap = vi.spyOn(fallback, "bootstrap");
    const client = new KnowledgeApiClient({
      fetchImpl: async () => response({ message: "offline" }, 503),
      fallbackFactory: async () => fallback,
    });

    const bootstrap = await client.bootstrap();

    expect(client.mode).toBe("local-fallback");
    expect(bootstrap.runtime.warning).toContain("offline");
    expect(fallbackBootstrap).toHaveBeenCalledOnce();
  });

  it("invokes native-style fetch without rebinding its receiver", async () => {
    const fetchImpl = vi.fn(function fetchWithWebApiReceiverCheck(
      this: undefined,
      url: string,
    ) {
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
    const fetchImpl = vi.fn(async (url: string) => {
      if (url === "/api/sources/repository") {
        return response({
          source: sourceDto({
            authority: "authoritative",
            id: "repo-1",
            kind: "repository",
            name: "Product",
            status: "healthy",
          }),
          syncRun: syncRunDto({
            id: "run-repo",
            sourceId: "repo-1",
            status: "succeeded",
          }),
        }, 202);
      }
      if (url === "/api/sources/slack") {
        return response({
          sources: [
            {
              source: sourceDto({
                authority: "observed",
                id: "slack-C1",
                kind: "slack",
                name: "engineering",
                status: "syncing",
              }),
              syncRun: syncRunDto({
                id: "run-slack",
                sourceId: "slack-C1",
                status: "queued",
              }),
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/confluence") {
        return response({
          sources: [
            {
              source: sourceDto({
                authority: "authoritative",
                id: "confluence-ENG",
                kind: "confluence",
                name: "Engineering",
                status: "degraded",
                lastErrorStage: "confluence_connector",
                lastErrorCode: "connector.http.rate_limit",
              }),
              syncRun: syncRunDto({
                id: "run-confluence",
                sourceId: "confluence-ENG",
                status: "failed",
                error: "Unavailable",
                failureStage: "confluence_connector",
                failureCode: "connector.http.rate_limit",
              }),
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/jira") {
        return response({
          sources: [
            {
              source: sourceDto({
                authority: "authoritative",
                id: "jira-ENG",
                kind: "jira",
                name: "Engineering Jira",
                status: "syncing",
              }),
              syncRun: syncRunDto({
                id: "run-jira",
                sourceId: "jira-ENG",
                status: "queued",
              }),
            },
          ],
        }, 202);
      }
      if (url === "/api/sources/slack-C1/access") {
        return response(sourceDto({
          authority: "observed",
          id: "slack-C1",
          kind: "slack",
          name: "engineering",
          status: "healthy",
        }));
      }
      if (url === "/api/sync-runs/run-slack") {
        return response(syncRunDto({
          id: "run-slack",
          sourceId: "slack-C1",
          status: "running",
          startedAt: null,
          failureStage: "confluence_connector",
          failureCode: "connector.transport.timeout",
        }));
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

  it("rejects absent or mismatched source synchronization identities", async () => {
    const sourceOne = sourceDto({
      id: "source-1",
      name: "Source one",
      kind: "repository",
      status: "healthy",
      authority: "authoritative",
    });
    const sourceTwo = sourceDto({
      id: "source-2",
      name: "Source two",
      kind: "repository",
      status: "healthy",
      authority: "authoritative",
    });
    const runOne = syncRunDto({
      id: "run-1",
      sourceId: "source-1",
      status: "queued",
    });
    const runTwo = syncRunDto({
      id: "run-2",
      sourceId: "source-2",
      status: "queued",
    });
    const invalidResponses = [
      {
        field: "sourceSync.source.id",
        payload: { syncRun: runOne },
        requestedSourceId: "source-1",
      },
      {
        field: "syncRun.id",
        payload: { source: sourceOne },
        requestedSourceId: "source-1",
      },
      {
        field: "sourceSync.syncRun.sourceId",
        payload: { source: sourceOne, syncRun: runTwo },
        requestedSourceId: "source-1",
      },
      {
        field: "sourceSync.source.id",
        payload: { source: sourceTwo, syncRun: runTwo },
        requestedSourceId: "source-1",
      },
    ];

    for (const invalid of invalidResponses) {
      const client = new KnowledgeApiClient({
        fetchImpl: async () => response(invalid.payload, 202),
      });
      let failure: unknown;
      try {
        await client.syncSource(invalid.requestedSourceId);
      } catch (error: unknown) {
        failure = error;
      }
      expect(failure).toBeInstanceOf(KnowledgeContractError);
      expect(failure).toMatchObject({ field: invalid.field });
    }
  });

  it("keeps managed source mutations unavailable in offline mode", async () => {
    const fallback = new LocalKnowledgeClient();
    const client = new KnowledgeApiClient({
      fetchImpl: async () => response({ message: "offline" }, 503),
      fallbackFactory: async () => fallback,
    });
    await client.bootstrap();

    await expect(
      client.createRepositorySource({
        name: "Nope",
        root: "/tmp/nope",
        codeAllowGlobs: [],
        codeDenyGlobs: [],
        projectIds: [],
        access: { users: [], groups: [], roles: [], services: [] },
      }),
    ).rejects.toThrow("Offline mode is read-only");
  });
});
