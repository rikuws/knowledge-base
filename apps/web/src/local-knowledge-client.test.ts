// @vitest-environment jsdom

import { beforeEach, describe, expect, it } from "vitest";
import type { AskRequest, SearchRequest } from "./api-client";
import { createOfflineBootstrap, LocalKnowledgeClient } from "./local-knowledge-client";

const unavailablePageRequest = {
  question: "What evidence is available?",
  scope: { type: "workspace", label: "All knowledge" },
} satisfies AskRequest;
const unavailableSearchRequest = {
  query: "missing evidence",
} satisfies SearchRequest;

describe("LocalKnowledgeClient", () => {
  beforeEach(() => sessionStorage.clear());

  it("exposes an honest empty workspace and persists only the offline answer", async () => {
    const bootstrap = createOfflineBootstrap("Network unavailable.");
    const client = new LocalKnowledgeClient(bootstrap);
    const answer = await client.ask({
      detail: "detailed",
      question: "How do we roll back?",
      scope: { type: "workspace", label: "All knowledge" },
    });

    expect((await client.bootstrap()).runtime.warning).toBe("Network unavailable.");
    expect(answer.insufficientEvidence).toBe(true);
    expect(answer.answerMarkdown).toContain("has not loaded sample data");
    expect(answer.citations).toEqual([]);
    expect(await new LocalKnowledgeClient(bootstrap).getAnswer(answer.id)).toEqual(answer);
    expect(await client.listDocuments()).toEqual({ items: [], total: 0 });
    expect(await client.listProjects()).toEqual({ items: [] });
    expect(await client.listPages()).toEqual({ items: [] });
  });

  it("fails closed for unavailable evidence and source mutations", async () => {
    const client = await LocalKnowledgeClient.create();

    await expect(client.getDocument("missing-document")).rejects.toThrow(
      "Documents are unavailable",
    );
    await expect(client.getProject("missing-project")).rejects.toThrow(
      "Projects are unavailable",
    );
    await expect(client.createPage(unavailablePageRequest)).rejects.toThrow(
      "Page creation requires",
    );
    await expect(client.getPage("missing-page")).rejects.toThrow(
      "Generated pages are unavailable",
    );
    await expect(client.syncSource("missing-source")).rejects.toThrow(
      "Offline mode is read-only",
    );
    await expect(client.getAnswer("missing")).rejects.toThrow("no longer available");
    expect(await client.search(unavailableSearchRequest)).toEqual(expect.objectContaining({
      hits: [],
      warnings: ["knowledge_service_unavailable"],
    }));
    expect(await client.sendFeedback("answer", { rating: "helpful" })).toEqual({
      accepted: true,
      feedback: { rating: "helpful" },
    });
  });
});
