import type {
  AskRequest,
  DocumentListFilters,
  DocumentListResponse,
  FallbackKnowledgeClient,
  FallbackKnowledgeClientFactoryOptions,
  FeedbackReceipt,
  FeedbackRequest,
  PageListResponse,
  ProjectListResponse,
  RequestOptions,
  SearchRequest,
  SearchResponse,
} from "./api-client";
import {
  normalizeAnswer,
  normalizeBootstrap,
  type KnowledgeAnswer,
  type KnowledgeBootstrap,
  type KnowledgeScope,
} from "./contracts";

const LOCAL_ANSWER_PREFIX = "knowledge.offline.answer.";

export type LocalAskRequest = AskRequest;

function storage(): Storage | undefined {
  try {
    return globalThis.sessionStorage;
  } catch {
    return undefined;
  }
}

function answerId(
  question: string,
  scope: KnowledgeScope,
): string {
  const scopeIdentity = scope.type === "workspace"
    ? "workspace:all"
    : `${scope.type}:${scope.id}`;
  const value = `${question}:${scopeIdentity}:${Date.now()}`;
  let result = 2166136261;
  for (const character of value) {
    result ^= character.codePointAt(0) ?? 0;
    result = Math.imul(result, 16777619);
  }
  return `offline-${(result >>> 0).toString(36)}`;
}

export function createOfflineBootstrap(warning?: string): KnowledgeBootstrap {
  return normalizeBootstrap({
    workspace: {
      id: "offline-knowledge",
      name: "Knowledge workspace",
      description:
        "The retrieval service is unavailable. Reconnect it to browse permission-filtered evidence and prepare cited answers.",
      productName: "Knowledge",
    },
    documents: [],
    recentDocuments: [],
    featuredDocuments: [],
    projects: [],
    sources: [],
    suggestedQuestions: [],
    stats: {
      documentCount: 0,
      sourceCount: 0,
      projectCount: 0,
      authoritativeCount: 0,
      reviewCount: 0,
    },
    runtime: {
      mode: "local-fallback",
      sourceManagement: "denied",
      warning:
        warning ||
        "The retrieval API is unavailable. No local or sample knowledge has been loaded.",
    },
  });
}

export class LocalKnowledgeClient implements FallbackKnowledgeClient {
  readonly mode = "local-fallback" as const;
  private readonly bootstrapValue: KnowledgeBootstrap;
  private readonly answers = new Map<string, KnowledgeAnswer>();

  constructor(bootstrap: KnowledgeBootstrap = createOfflineBootstrap()) {
    this.bootstrapValue = bootstrap;
  }

  static async create(
    _options?: FallbackKnowledgeClientFactoryOptions,
  ): Promise<LocalKnowledgeClient> {
    return new LocalKnowledgeClient();
  }

  async bootstrap(_options?: RequestOptions): Promise<KnowledgeBootstrap> {
    return this.bootstrapValue;
  }

  async listDocuments(
    _filters?: DocumentListFilters,
    _options?: RequestOptions,
  ): Promise<DocumentListResponse> {
    return { items: [], total: 0 };
  }

  async getDocument(_id: string, _options?: RequestOptions): Promise<never> {
    throw new Error(
      "Documents are unavailable while the retrieval service is offline.",
    );
  }

  async listProjects(
    _options?: RequestOptions,
  ): Promise<Pick<ProjectListResponse, "items">> {
    return { items: [] };
  }

  async getProject(_id: string, _options?: RequestOptions): Promise<never> {
    throw new Error(
      "Projects are unavailable while the retrieval service is offline.",
    );
  }

  async ask(
    { question, scope, detail }: LocalAskRequest,
    _options?: RequestOptions,
  ): Promise<KnowledgeAnswer> {
    const answer = normalizeAnswer({
      id: answerId(question, scope),
      question,
      answerMarkdown: [
        "## Knowledge service unavailable",
        "",
        "No evidence was retrieved because the knowledge service is offline. The interface has not loaded sample data or filled the gap with general model knowledge.",
        "",
        "Restore the retrieval API and ask this question again.",
      ].join("\n"),
      insufficientEvidence: true,
      scope,
      detail,
      citations: [],
      followUps: [],
      createdAt: new Date().toISOString(),
    });
    this.answers.set(answer.id, answer);
    try {
      storage()?.setItem(`${LOCAL_ANSWER_PREFIX}${answer.id}`, JSON.stringify(answer));
    } catch {
      // Offline answers still render when browser storage is disabled.
    }
    return answer;
  }

  async search(
    request: SearchRequest,
    _options?: RequestOptions,
  ): Promise<SearchResponse> {
    return {
      query: request?.query ?? "",
      hits: [],
      results: [],
      totalCandidates: 0,
      tookMillis: 0,
      generatedAt: new Date().toISOString(),
      warnings: ["knowledge_service_unavailable"],
    };
  }

  async getAnswer(id: string, _options?: RequestOptions): Promise<KnowledgeAnswer> {
    const current = this.answers.get(id);
    if (current) return current;
    try {
      const saved = storage()?.getItem(`${LOCAL_ANSWER_PREFIX}${id}`);
      if (saved) return normalizeAnswer(JSON.parse(saved));
    } catch {
      // Fall through to the actionable error below.
    }
    throw new Error("That offline answer is no longer available. Ask again after reconnecting.");
  }

  async listPages(
    _options?: RequestOptions,
  ): Promise<Pick<PageListResponse, "items">> {
    return { items: [] };
  }

  async createPage(_request: AskRequest, _options?: RequestOptions): Promise<never> {
    throw new Error(
      "Page creation requires the retrieval service. Reconnect it and try again.",
    );
  }

  async getPage(_id: string, _options?: RequestOptions): Promise<never> {
    throw new Error(
      "Generated pages are unavailable while the retrieval service is offline.",
    );
  }

  async sendFeedback(
    _id: string,
    feedback: FeedbackRequest,
    _options?: RequestOptions,
  ): Promise<FeedbackReceipt> {
    return { accepted: true, feedback };
  }

  async syncSource(_id: string, _options?: RequestOptions): Promise<never> {
    throw new Error(
      "Source sync requires the retrieval API. Offline mode is read-only.",
    );
  }
}
