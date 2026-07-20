import { normalizeAnswer, normalizeBootstrap } from "./contracts.js";

const LOCAL_ANSWER_PREFIX = "knowledge.offline.answer.";

function storage() {
  try {
    return globalThis.sessionStorage;
  } catch {
    return undefined;
  }
}

function answerId(question, scope) {
  const value = `${question}:${scope.type}:${scope.id || "all"}:${Date.now()}`;
  let result = 2166136261;
  for (const character of value) {
    result ^= character.codePointAt(0);
    result = Math.imul(result, 16777619);
  }
  return `offline-${(result >>> 0).toString(36)}`;
}

export function createOfflineBootstrap(warning) {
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

export class LocalKnowledgeClient {
  constructor(bootstrap = createOfflineBootstrap()) {
    this.mode = "local-fallback";
    this.bootstrapValue = bootstrap;
    this.answers = new Map();
  }

  static async create() {
    return new LocalKnowledgeClient();
  }

  async bootstrap() {
    return this.bootstrapValue;
  }

  async listDocuments() {
    return { items: [], total: 0 };
  }

  async getDocument() {
    throw new Error(
      "Documents are unavailable while the retrieval service is offline.",
    );
  }

  async listProjects() {
    return { items: [] };
  }

  async getProject() {
    throw new Error(
      "Projects are unavailable while the retrieval service is offline.",
    );
  }

  async ask({ question, scope, detail }) {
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

  async search() {
    return {
      hits: [],
      results: [],
      totalCandidates: 0,
      warnings: ["knowledge_service_unavailable"],
    };
  }

  async getAnswer(id) {
    if (this.answers.has(id)) return this.answers.get(id);
    try {
      const saved = storage()?.getItem(`${LOCAL_ANSWER_PREFIX}${id}`);
      if (saved) return normalizeAnswer(JSON.parse(saved));
    } catch {
      // Fall through to the actionable error below.
    }
    throw new Error("That offline answer is no longer available. Ask again after reconnecting.");
  }

  async listPages() {
    return { items: [] };
  }

  async createPage() {
    throw new Error(
      "Page creation requires the retrieval service. Reconnect it and try again.",
    );
  }

  async getPage() {
    throw new Error(
      "Generated pages are unavailable while the retrieval service is offline.",
    );
  }

  async sendFeedback(_id, feedback) {
    return { accepted: true, feedback };
  }

  async syncSource() {
    throw new Error(
      "Source sync requires the retrieval API. Offline mode is read-only.",
    );
  }
}
