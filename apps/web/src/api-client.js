import {
  normalizeAnswer,
  normalizeBootstrap,
  normalizeDocument,
  normalizePage,
  normalizePageSummary,
  normalizeProject,
  normalizeSource,
  normalizeSyncRun,
} from "./contracts.js";
import { LocalKnowledgeClient } from "./local-knowledge-client.js";

export class KnowledgeApiError extends Error {
  constructor(message, { status, cause } = {}) {
    super(message, { cause });
    this.name = "KnowledgeApiError";
    this.status = status;
  }
}

function endpoint(baseUrl, path) {
  return `${baseUrl.replace(/\/$/u, "")}/${path.replace(/^\//u, "")}`;
}

function queryString(values) {
  const query = new URLSearchParams();
  for (const [key, value] of Object.entries(values)) {
    if (value !== undefined && value !== null && value !== "") {
      query.set(key, String(value));
    }
  }
  const serialized = query.toString();
  return serialized ? `?${serialized}` : "";
}

function normalizeSourceSyncResponse(value) {
  return {
    ...value,
    source: value.source ? normalizeSource(value.source) : undefined,
    syncRun: value.syncRun ? normalizeSyncRun(value.syncRun) : undefined,
  };
}

function normalizeMultiSourceSyncResponse(value) {
  const sources = Array.isArray(value.sources) ? value.sources : [];
  return { ...value, sources: sources.map(normalizeSourceSyncResponse) };
}

async function errorMessage(response) {
  try {
    const body = await response.json();
    return body?.message || body?.error;
  } catch {
    return undefined;
  }
}

export class KnowledgeApiClient {
  constructor({
    baseUrl = "/api",
    fetchImpl = globalThis.fetch,
    fallbackFactory = (options) => LocalKnowledgeClient.create(options),
  } = {}) {
    this.baseUrl = baseUrl;
    this.fetchImpl = fetchImpl;
    this.fallbackFactory = fallbackFactory;
    this.mode = "unknown";
    this.fallback = null;
  }

  async request(path, { body, method = "GET", signal } = {}) {
    if (typeof this.fetchImpl !== "function") {
      throw new KnowledgeApiError("The browser fetch API is unavailable.");
    }
    let response;
    try {
      // Native Window.fetch is a Web API function, not an object method. Calling
      // it as `this.fetchImpl(...)` gives it the client as its receiver and
      // Chromium rejects that with "Illegal invocation" before any request is
      // dispatched. Detach the configured function before invoking it.
      const fetchRequest = this.fetchImpl;
      response = await fetchRequest(endpoint(this.baseUrl, path), {
        cache: method === "GET" ? "no-store" : undefined,
        credentials: "same-origin",
        headers: body ? { "Content-Type": "application/json" } : undefined,
        method,
        signal,
        ...(body ? { body: JSON.stringify(body) } : {}),
      });
    } catch (cause) {
      if (cause?.name === "AbortError") throw cause;
      throw new KnowledgeApiError("The knowledge service could not be reached.", {
        cause,
      });
    }
    if (!response.ok) {
      const detail = await errorMessage(response);
      throw new KnowledgeApiError(
        detail || `The knowledge service returned HTTP ${response.status}.`,
        { status: response.status },
      );
    }
    if (response.status === 204) return {};
    return response.json();
  }

  async bootstrap({ signal } = {}) {
    try {
      return await this.refreshBootstrap({ signal });
    } catch (error) {
      if (error?.name === "AbortError") throw error;
      this.fallback = await this.fallbackFactory({ fetchImpl: this.fetchImpl });
      this.mode = "local-fallback";
      const value = await this.fallback.bootstrap();
      return {
        ...value,
        runtime: {
          ...value.runtime,
          mode: "local-fallback",
          warning: `${error.message} ${value.runtime?.warning || ""}`.trim(),
        },
      };
    }
  }

  async refreshBootstrap({ signal } = {}) {
    const value = normalizeBootstrap(await this.request("/bootstrap", { signal }));
    this.mode = "live";
    return {
      ...value,
      runtime: { ...value.runtime, mode: "live", warning: undefined },
    };
  }

  active() {
    if (this.mode === "local-fallback" && this.fallback) return this.fallback;
    return null;
  }

  async listDocuments(filters = {}, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.listDocuments(filters);
    const payload = await this.request(
      `/documents${queryString({
        q: filters.q,
        kind: filters.kind,
        scopeType: filters.scopeType,
        scopeId: filters.scopeId,
        limit: filters.limit,
        offset: filters.offset,
      })}`,
      options,
    );
    const items = Array.isArray(payload.items) ? payload.items : [];
    const total = Number(payload.total);
    return {
      ...payload,
      items: items.map(normalizeDocument),
      total: Number.isFinite(total) ? total : items.length,
    };
  }

  async getDocument(id, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.getDocument(id);
    const payload = await this.request(`/documents/${encodeURIComponent(id)}`, options);
    const document = normalizeDocument(payload.document);
    const related = Array.isArray(payload.related)
      ? payload.related.map(normalizeDocument)
      : [];
    return { ...payload, document, related };
  }

  async listProjects(options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.listProjects();
    const payload = await this.request("/projects", options);
    const items = Array.isArray(payload.items) ? payload.items : [];
    return { ...payload, items: items.map(normalizeProject) };
  }

  async getProject(id, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.getProject(id);
    return normalizeProject(
      await this.request(`/projects/${encodeURIComponent(id)}`, options),
    );
  }

  async ask(request, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.ask(request);
    return normalizeAnswer(
      await this.request("/ask", { ...options, body: request, method: "POST" }),
    );
  }

  async search(request, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.search(request);
    const payload = await this.request("/search", {
      ...options,
      body: request,
      method: "POST",
    });
    const hits = Array.isArray(payload.hits) ? payload.hits : [];
    return {
      ...payload,
      hits,
      results: hits.map((hit, index) => {
        const metadata = hit?.metadata || {};
        const kind = String(metadata.documentKind || "other")
          .toLocaleLowerCase("en")
          .replaceAll("_", "-");
        return {
          document: normalizeDocument(
            {
              id: hit.documentId,
              title: hit.title,
              kind,
              summary: hit.excerpt,
              bodyMarkdown: hit.contextualText || hit.excerpt,
              sourceId: hit.sourceId,
              sourceLocator: hit.url,
            },
            index,
          ),
          matchedFields: ["retrieval"],
          score: Number(hit.scores?.final) || 0,
          hit,
        };
      }),
    };
  }

  async getAnswer(id, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.getAnswer(id);
    return normalizeAnswer(
      await this.request(`/answers/${encodeURIComponent(id)}`, options),
    );
  }

  async listPages(options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.listPages();
    const payload = await this.request("/pages", options);
    const items = Array.isArray(payload.items) ? payload.items : [];
    return { ...payload, items: items.map(normalizePageSummary) };
  }

  async createPage(request, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.createPage(request);
    return normalizePage(
      await this.request("/pages", { ...options, body: request, method: "POST" }),
    );
  }

  async getPage(id, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.getPage(id);
    return normalizePage(
      await this.request(`/pages/${encodeURIComponent(id)}`, options),
    );
  }

  async sendFeedback(id, feedback, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.sendFeedback(id, feedback);
    return this.request(`/answers/${encodeURIComponent(id)}/feedback`, {
      ...options,
      body: feedback,
      method: "POST",
    });
  }

  async syncSource(id, options = {}) {
    const fallback = this.active();
    if (fallback) return fallback.syncSource(id);
    const payload = await this.request(`/sources/${encodeURIComponent(id)}/sync`, {
      ...options,
      method: "POST",
    });
    return normalizeSourceSyncResponse(payload);
  }

  async getSyncRun(id, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeSyncRun(
      await this.request(`/sync-runs/${encodeURIComponent(id)}`, options),
    );
  }

  async createRepositorySource(source, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeSourceSyncResponse(
      await this.request("/sources/repository", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createSlackSources(source, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/slack", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createConfluenceSources(source, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/confluence", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async createJiraSources(source, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeMultiSourceSyncResponse(
      await this.request("/sources/jira", {
        ...options,
        body: source,
        method: "POST",
      }),
    );
  }

  async updateSourceAccess(id, access, options = {}) {
    this.requireLiveSourceManagement();
    return normalizeSource(
      await this.request(`/sources/${encodeURIComponent(id)}/access`, {
        ...options,
        body: access,
        method: "POST",
      }),
    );
  }

  requireLiveSourceManagement() {
    if (this.active()) {
      throw new KnowledgeApiError(
        "Source management requires the retrieval API. Offline mode is read-only.",
      );
    }
  }
}

export const knowledgeApi = new KnowledgeApiClient();
