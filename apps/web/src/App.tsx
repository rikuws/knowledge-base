import { WarningCircle } from "@phosphor-icons/react";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import {
  DEFAULT_ANSWER_DETAIL,
  DEFAULT_PAGE_ANSWER_DETAIL,
  normalizeAnswerDetail,
} from "./answer-detail";
import type { AnswerDetail } from "./answer-detail";
import { knowledgeApi } from "./api-client";
import type {
  KnowledgeClient,
  RequestOptions,
  SearchFilters,
  SourceSyncResponse,
} from "./api-client";
import { normalizeBootstrap } from "./contracts";
import type {
  KnowledgeAnswer,
  KnowledgeBootstrap,
  KnowledgeDocument,
  KnowledgePage as KnowledgePageModel,
  KnowledgePageSummary,
  KnowledgeProject,
  KnowledgeScope,
  KnowledgeSource,
  KnowledgeSyncRun,
  SourceStatus,
} from "./contracts";
import { brandConfig } from "./branding";
import type { BrandConfig } from "./branding";
import type {
  ConfluenceSourceRequest,
  JiraSourceRequest,
  RepositorySourceRequest,
  SlackSourceRequest,
  SourceAccessRequest,
  SourceConnectionRequest,
} from "./source-connection";
import {
  buildKnowledgeScopes,
  isActiveSyncStatus,
  isSyncInProgressStatus,
  isUnsuccessfulSyncStatus,
  isWorkspaceProject,
  searchDocuments,
  serializeAgentJson,
  serializeAnswerMarkdown,
  serializeDocumentMarkdown,
  scopeKey,
  syncFailureMessage,
} from "./knowledge-utils";
import { isSafeSourceLocator } from "./source-locator";
import {
  bootstrapPrincipalContextRevision,
  reconcilePrincipalContext,
} from "./principal-context";
import {
  answerPath,
  buildAskPath,
  documentPath,
  pagePath,
  useHistoryRouter,
} from "./router";
import type { Route, RouteView } from "./router";
import { loadPermissionBearingRoute } from "./route-data";
import { AgentView } from "./components/AgentView";
import type { AgentSourceActionProps } from "./components/AgentView";
import { AnswerPage } from "./components/AnswerPage";
import { AskPage } from "./components/AskPage";
import { CatalogPage, isCatalogKind } from "./components/CatalogPage";
import { ConnectSourceDialog } from "./components/ConnectSourceDialog";
import type { SourceDialogSubmission } from "./components/ConnectSourceDialog";
import { DocumentPage } from "./components/DocumentPage";
import type { SourceLocatorTarget } from "./components/DocumentPage";
import { SourceLocatorDialog } from "./components/SourceLocatorDialog";
import { HomePage } from "./components/HomePage";
import {
  CreatePagePage,
  KnowledgePage,
  PagesPage,
} from "./components/PagesPage";
import { ProjectPage, ProjectsPage } from "./components/ProjectsPage";
import { SearchDialog } from "./components/SearchDialog";
import type { SearchResult } from "./components/SearchDialog";
import { Sidebar } from "./components/Sidebar";
import type { SidebarSection } from "./components/Sidebar";
import { SourcesPage } from "./components/SourcesPage";
import type { SourceSyncUiState } from "./components/SourcesPage";
import { StatePanel } from "./components/StatePanel";
import { Toast } from "./components/Toast";
import type { ToastTone } from "./components/Toast";
import { TopBar } from "./components/TopBar";

type LoadState =
  | { status: "loading" }
  | { status: "ready"; data: KnowledgeBootstrap }
  | { status: "error"; error: string };

type PagesState =
  | { status: "idle" | "loading" | "ready"; items: KnowledgePageSummary[] }
  | { status: "error"; items: KnowledgePageSummary[]; error: string };

type PageCreateState =
  | { status: "idle" | "loading" }
  | { status: "error"; error: string };

interface DocumentRouteData {
  document: KnowledgeDocument;
  related?: KnowledgeDocument[];
}

type RouteData =
  | DocumentRouteData
  | KnowledgeProject
  | KnowledgeAnswer
  | KnowledgePageModel;

type RouteState =
  | { key: string; status: "idle" | "loading" }
  | { key: string; status: "ready"; data: RouteData }
  | { key: string; status: "error"; error: string };

interface PendingAsk {
  id: number;
  question: string;
  scope: KnowledgeScope;
  detail: AnswerDetail;
}

type RetrievalSearchState =
  | { query: string; status: "idle" | "loading" | "ready"; results: SearchResult[] }
  | { query: string; status: "error"; results: SearchResult[]; error: string };

type ConnectTarget =
  | { intent: "connect"; source?: never }
  | { intent: "access"; source: KnowledgeSource };

interface ToastState {
  message: string;
  tone: ToastTone;
}

interface SyncPoll {
  controller: AbortController;
  runId: string;
  createdAt: string;
}

type SyncRunDescriptor = Pick<
  KnowledgeSyncRun,
  "createdAt" | "id" | "sourceId" | "status"
>;

interface AppProps {
  brand?: BrandConfig;
  client?: KnowledgeClient;
  initialBootstrap?: KnowledgeBootstrap | null;
}

interface RefreshOptions extends RequestOptions {
  includeSources?: boolean;
}

function errorName(error: unknown): string {
  return typeof error === "object"
    && error !== null
    && "name" in error
    && typeof error.name === "string"
    ? error.name
    : "";
}

function errorMessage(error: unknown, fallback: string): string {
  return typeof error === "object"
    && error !== null
    && "message" in error
    && typeof error.message === "string"
    && error.message
    ? error.message
    : fallback;
}

function isSourceAccessRequest(
  request: SourceAccessRequest | SourceConnectionRequest,
): request is SourceAccessRequest {
  return "users" in request && "groups" in request;
}

function isRepositorySourceRequest(
  request: SourceAccessRequest | SourceConnectionRequest,
): request is RepositorySourceRequest {
  return "root" in request;
}

function isSlackSourceRequest(
  request: SourceAccessRequest | SourceConnectionRequest,
): request is SlackSourceRequest {
  return "channelIds" in request;
}

function isConfluenceSourceRequest(
  request: SourceAccessRequest | SourceConnectionRequest,
): request is ConfluenceSourceRequest {
  return "spaceKeys" in request;
}

function isJiraSourceRequest(
  request: SourceAccessRequest | SourceConnectionRequest,
): request is JiraSourceRequest {
  return "projectKeys" in request;
}

function isDocumentRouteData(data: RouteData | null): data is DocumentRouteData {
  return data !== null && "document" in data;
}

function isProjectRouteData(data: RouteData | null): data is KnowledgeProject {
  return data !== null && "sourceIds" in data && "documents" in data;
}

function isAnswerRouteData(data: RouteData | null): data is KnowledgeAnswer {
  return data !== null && "answerMarkdown" in data;
}

function isPageRouteData(data: RouteData | null): data is KnowledgePageModel {
  return data !== null && "bodyMarkdown" in data && "question" in data;
}

function initialLoadState(initialBootstrap: KnowledgeBootstrap | null | undefined): LoadState {
  if (!initialBootstrap) return { status: "loading" };
  return {
    status: "ready",
    data: normalizeBootstrap(initialBootstrap),
  };
}

function requestOptions(signal: AbortSignal | undefined): RequestOptions {
  return signal ? { signal } : {};
}

function activeSection(route: Route): SidebarSection {
  if (["home", "ask", "answer"].includes(route.name)) return "ask";
  if (["pages", "page-new", "page"].includes(route.name)) return "pages";
  if (route.name === "project" || route.name === "projects") return "projects";
  if (route.name === "sources") return "sources";
  return "browse";
}

function requestPageList(client: KnowledgeClient, options: RequestOptions = {}) {
  return typeof client.listPages === "function"
    ? client.listPages(options)
    : Promise.resolve({ items: [] });
}

function uniqueDocuments(
  values: readonly (KnowledgeDocument | null | undefined)[],
): KnowledgeDocument[] {
  const seen = new Set<string>();
  return values.filter((document): document is KnowledgeDocument => {
    if (!document || seen.has(document.id)) return false;
    seen.add(document.id);
    return true;
  });
}

function mergeSourceViews(
  current: readonly KnowledgeSource[],
  incoming: readonly KnowledgeSource[],
): KnowledgeSource[] {
  const replacements = new Map(incoming.map((source) => [source.id, source]));
  const merged = current.map((source) => {
    const replacement = replacements.get(source.id);
    replacements.delete(source.id);
    return replacement ? { ...source, ...replacement } : source;
  });
  return [...merged, ...replacements.values()];
}

function waitForPoll(milliseconds: number, signal: AbortSignal): Promise<boolean> {
  return new Promise<boolean>((resolve) => {
    if (signal.aborted) {
      resolve(false);
      return;
    }
    const timer = window.setTimeout(() => {
      signal.removeEventListener("abort", cancel);
      resolve(true);
    }, milliseconds);
    function cancel() {
      window.clearTimeout(timer);
      resolve(false);
    }
    signal.addEventListener("abort", cancel, { once: true });
  });
}

const SYNC_POLL_INTERVAL_MILLIS = 2_500;
const SYNC_POLL_MAX_RETRY_DELAY_MILLIS = 30_000;
const SYNC_POLL_FAILURE_NOTICE_THRESHOLD = 3;

function isDemonstrablyOlderSyncRun(
  incomingRun: Pick<KnowledgeSyncRun, "createdAt" | "id"> | undefined,
  existingRunId: string | undefined,
  existingCreatedAt: string | undefined,
): boolean {
  if (!incomingRun?.id || !existingRunId || incomingRun.id === existingRunId) return false;
  const incomingTime = Date.parse(incomingRun.createdAt || "");
  const existingTime = Date.parse(existingCreatedAt || "");
  return Number.isFinite(incomingTime)
    && Number.isFinite(existingTime)
    && incomingTime < existingTime;
}

function isActiveRunStatus(
  status: SourceSyncUiState["status"],
): status is "queued" | "running" {
  return status === "queued" || status === "running";
}

function syncFailureDetails(
  failureCode: string | undefined,
  failureStage: string | undefined,
): Pick<KnowledgeSyncRun, "failureCode" | "failureStage"> {
  return {
    ...(failureCode ? { failureCode } : {}),
    ...(failureStage ? { failureStage } : {}),
  };
}

export function App({ brand = brandConfig, client = knowledgeApi, initialBootstrap = null }: AppProps) {
  const { navigate, route } = useHistoryRouter();
  const [loadState, setLoadState] = useState(() => initialLoadState(initialBootstrap));
  const initialData = loadState.status === "ready" ? loadState.data : null;
  const [documents, setDocuments] = useState(
    () => initialData?.documents || [],
  );
  const [documentTotal, setDocumentTotal] = useState(
    () => Math.max(
      initialData?.stats.documentCount || 0,
      initialData?.documents.length || 0,
    ),
  );
  const [loadingMoreDocuments, setLoadingMoreDocuments] = useState(false);
  const [projects, setProjects] = useState(
    () => initialData?.projects || [],
  );
  const [sources, setSources] = useState(
    () => initialData?.sources || [],
  );
  const [pagesState, setPagesState] = useState<PagesState>({
    status: "idle",
    items: [],
  });
  const [pageCreateState, setPageCreateState] = useState<PageCreateState>({
    status: "idle",
  });
  const [routeState, setRouteState] = useState<RouteState>({
    key: "",
    status: "idle",
  });
  const [scope, setScope] = useState<KnowledgeScope>({
    type: "workspace",
    label: "All knowledge",
  });
  const [answerDetail, setAnswerDetail] = useState<AnswerDetail>(DEFAULT_ANSWER_DETAIL);
  const [pageAnswerDetail, setPageAnswerDetail] = useState<AnswerDetail>(
    DEFAULT_PAGE_ANSWER_DETAIL,
  );
  const [pendingAsk, setPendingAsk] = useState<PendingAsk | null>(null);
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [retrievalSearch, setRetrievalSearch] = useState<RetrievalSearchState>({
    query: "",
    status: "idle",
    results: [],
  });
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [connectTarget, setConnectTarget] = useState<ConnectTarget | null>(null);
  const [sourceTarget, setSourceTarget] = useState<SourceLocatorTarget | null>(null);
  const [toast, setToast] = useState<ToastState>({ message: "", tone: "success" });
  const [syncState, setSyncState] = useState<Record<string, SourceSyncUiState>>({});
  const [routeRevalidationEpoch, setRouteRevalidationEpoch] = useState(0);
  const [workspaceEpoch, setWorkspaceEpoch] = useState(0);
  const askSequence = useRef(0);
  const principalRevisionRef = useRef(
    bootstrapPrincipalContextRevision(initialData),
  );
  const connectRequestController = useRef<AbortController | null>(null);
  const pageCreateController = useRef<AbortController | null>(null);
  const managementRequestControllers = useRef(new Set<AbortController>());
  const toastTimer = useRef<number | undefined>(undefined);
  const syncPollControllers = useRef(new Map<string, SyncPoll>());
  const mainContentRef = useRef<HTMLDivElement | null>(null);
  const previousRouteKeyRef = useRef(route.key);
  const sourcesRef = useRef(sources);
  const syncStateRef = useRef(syncState);
  sourcesRef.current = sources;
  syncStateRef.current = syncState;

  const bootstrap = loadState.status === "ready" ? loadState.data : null;
  const principalContextRevision = bootstrapPrincipalContextRevision(bootstrap);
  const runtimeMode = bootstrap?.runtime?.mode || client.mode || "live";
  const sourceManagementAllowed =
    runtimeMode === "live" && bootstrap?.runtime?.sourceManagement === "allowed";

  const resetPermissionBearingUi = useCallback(() => {
    for (const controller of managementRequestControllers.current) controller.abort();
    managementRequestControllers.current.clear();
    connectRequestController.current = null;
    pageCreateController.current?.abort();
    pageCreateController.current = null;
    for (const { controller } of syncPollControllers.current.values()) {
      controller.abort();
    }
    syncPollControllers.current.clear();
    window.clearTimeout(toastTimer.current);
    askSequence.current = 0;
    setDocuments([]);
    setDocumentTotal(0);
    setLoadingMoreDocuments(false);
    setProjects([]);
    setSources([]);
    setPagesState({ status: "idle", items: [] });
    setPageCreateState({ status: "idle" });
    setRouteState({ key: "", status: "idle" });
    setScope({ type: "workspace", label: "All knowledge" });
    setAnswerDetail(DEFAULT_ANSWER_DETAIL);
    setPageAnswerDetail(DEFAULT_PAGE_ANSWER_DETAIL);
    setPendingAsk(null);
    setSearchOpen(false);
    setSearchQuery("");
    setRetrievalSearch({ query: "", status: "idle", results: [] });
    setSidebarOpen(false);
    setConnectTarget(null);
    setSourceTarget(null);
    setToast({ message: "", tone: "success" });
    setSyncState({});
    setWorkspaceEpoch((current) => current + 1);
    navigate("/", { replace: true });
  }, [navigate]);

  const commitWorkspaceBootstrap = useCallback((
    nextBootstrap: KnowledgeBootstrap,
    nextDocuments?: KnowledgeDocument[],
    nextProjects?: KnowledgeProject[],
    nextDocumentTotal?: number,
    nextPages?: KnowledgePageSummary[],
  ) => {
    const transition = reconcilePrincipalContext(
      principalRevisionRef.current,
      nextBootstrap,
    );
    principalRevisionRef.current = transition.revision;
    if (transition.changed) resetPermissionBearingUi();

    const documentsValue = nextDocuments || nextBootstrap.documents;
    const projectsValue = nextProjects || nextBootstrap.projects;
    const normalized = {
      ...nextBootstrap,
      documents: documentsValue,
      projects: projectsValue,
    };
    setDocuments(documentsValue);
    setDocumentTotal(
      nextDocumentTotal ?? Math.max(nextBootstrap.stats.documentCount, documentsValue.length),
    );
    setProjects(projectsValue);
    setSources(nextBootstrap.sources);
    if (nextPages) {
      setPagesState({ status: "ready", items: nextPages });
    }
    setLoadState({ status: "ready", data: normalized });
    return transition.changed;
  }, [resetPermissionBearingUi]);

  const loadBootstrap = useCallback(async ({ signal }: RequestOptions = {}) => {
    setLoadState({ status: "loading" });
    setPagesState((current) => ({ status: "loading", items: current.items }));
    try {
      const options = requestOptions(signal);
      const nextBootstrap = await client.bootstrap(options);
      const [documentsResult, projectsResult, pagesResult] = await Promise.allSettled([
        client.listDocuments({ limit: 500 }, options),
        client.listProjects(options),
        requestPageList(client, options),
      ]);
      if (signal?.aborted) return;
      const nextDocuments =
        documentsResult.status === "fulfilled"
          ? documentsResult.value.items
          : nextBootstrap.documents;
      const nextProjects =
        projectsResult.status === "fulfilled"
          ? projectsResult.value.items
          : nextBootstrap.projects;
      const nextPages =
        pagesResult.status === "fulfilled" ? pagesResult.value.items : undefined;
      commitWorkspaceBootstrap(
        nextBootstrap,
        nextDocuments,
        nextProjects,
        documentsResult.status === "fulfilled" ? documentsResult.value.total : undefined,
        nextPages,
      );
      if (pagesResult.status === "rejected") {
        setPagesState({
          status: "error",
          items: [],
          error: errorMessage(pagesResult.reason, "Pages could not be loaded."),
        });
      }
    } catch (error) {
      if (errorName(error) === "AbortError") return;
      setLoadState({
        status: "error",
        error: errorMessage(error, "The knowledge workspace could not be loaded."),
      });
    }
  }, [client, commitWorkspaceBootstrap]);

  const loadPages = useCallback(async ({ signal }: RequestOptions = {}) => {
    setPagesState((current) => ({ status: "loading", items: current.items }));
    try {
      const result = await requestPageList(client, requestOptions(signal));
      if (signal?.aborted) return;
      setPagesState({ status: "ready", items: result.items });
    } catch (error) {
      if (errorName(error) === "AbortError") return;
      setPagesState({
        status: "error",
        items: [],
        error: errorMessage(error, "Pages could not be loaded."),
      });
    }
  }, [client]);

  useEffect(() => {
    if (initialBootstrap) return undefined;
    const controller = new AbortController();
    queueMicrotask(() => {
      if (!controller.signal.aborted) {
        void loadBootstrap({ signal: controller.signal });
      }
    });
    return () => controller.abort();
  }, [initialBootstrap, loadBootstrap]);

  useEffect(() => {
    if (loadState.status !== "ready" || pagesState.status !== "idle") return undefined;
    const controller = new AbortController();
    void loadPages({ signal: controller.signal });
    return () => controller.abort();
  }, [loadPages, loadState.status, pagesState.status]);

  const userProjects = useMemo(
    () => projects.filter((project) => !isWorkspaceProject(project)),
    [projects],
  );
  const scopes = useMemo(() => buildKnowledgeScopes(userProjects), [userProjects]);

  const suggestedSearchResults = useMemo(
    () => searchDocuments(documents, ""),
    [documents],
  );
  const searchResults = searchQuery.trim()
    ? retrievalSearch.results
    : suggestedSearchResults;

  useEffect(() => {
    const query = searchQuery.trim();
    if (!searchOpen || !query || runtimeSearchUnavailable(bootstrap, client)) {
      setRetrievalSearch({ query, status: "idle", results: [] });
      return undefined;
    }

    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      setRetrievalSearch({ query, status: "loading", results: [] });
      try {
        const result = await client.search(
          {
            query,
            filters: searchFiltersForScope(scope),
            limit: 20,
            candidateLimit: 80,
            includeNeighborContext: true,
            neighborRadius: 1,
          },
          { signal: controller.signal },
        );
        if (!controller.signal.aborted) {
          setRetrievalSearch({
            query,
            status: "ready",
            results: result.results,
          });
        }
      } catch (error) {
        if (errorName(error) !== "AbortError") {
          setRetrievalSearch({
            query,
            status: "error",
            results: [],
            error: errorMessage(error, "Knowledge search could not be completed."),
          });
        }
      }
    }, 180);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [bootstrap, client, scope, searchOpen, searchQuery]);

  const showToast = useCallback((message: string, tone: ToastTone = "success") => {
    setToast({ message, tone });
    window.clearTimeout(toastTimer.current);
    toastTimer.current = window.setTimeout(
      () => setToast({ message: "", tone: "success" }),
      2600,
    );
  }, []);

  useEffect(() => () => window.clearTimeout(toastTimer.current), []);

  useEffect(
    () => () => {
      pageCreateController.current?.abort();
      for (const controller of managementRequestControllers.current) controller.abort();
      managementRequestControllers.current.clear();
      for (const { controller } of syncPollControllers.current.values()) {
        controller.abort();
      }
      syncPollControllers.current.clear();
    },
    [],
  );

  const refreshKnowledgeCollections = useCallback(async ({
    includeSources = false,
    signal,
  }: RefreshOptions = {}) => {
    const [documentsResult, projectsResult, pagesResult, bootstrapResult] =
      await Promise.allSettled([
      client.listDocuments({ limit: 500 }, requestOptions(signal)),
      client.listProjects(requestOptions(signal)),
      requestPageList(client, requestOptions(signal)),
      includeSources
        ? client.refreshBootstrap(requestOptions(signal))
        : Promise.resolve<KnowledgeBootstrap | undefined>(undefined),
    ] as const);
    if (signal?.aborted) return false;
    const nextDocuments =
      documentsResult.status === "fulfilled" ? documentsResult.value.items : undefined;
    const nextDocumentTotal =
      documentsResult.status === "fulfilled" ? documentsResult.value.total : undefined;
    const nextProjects =
      projectsResult.status === "fulfilled" ? projectsResult.value.items : undefined;
    const nextPages =
      pagesResult.status === "fulfilled" ? pagesResult.value.items : undefined;
    const refreshedBootstrap =
      bootstrapResult?.status === "fulfilled" ? bootstrapResult.value : undefined;

    if (refreshedBootstrap) {
      commitWorkspaceBootstrap(
        refreshedBootstrap,
        nextDocuments,
        nextProjects,
        nextDocumentTotal,
        nextPages,
      );
    } else {
      if (nextDocuments) {
        setDocuments(nextDocuments);
        if (nextDocumentTotal !== undefined) setDocumentTotal(nextDocumentTotal);
      }
      if (nextProjects) setProjects(nextProjects);
      if (nextPages) setPagesState({ status: "ready", items: nextPages });
      setLoadState((current) => {
        if (current.status !== "ready") return current;
        return {
          status: "ready",
          data: {
            ...current.data,
            documents: nextDocuments || current.data.documents,
            projects: nextProjects || current.data.projects,
          },
        };
      });
    }
    const allCollectionsRefreshed = documentsResult.status === "fulfilled"
      && projectsResult.status === "fulfilled"
      && pagesResult.status === "fulfilled";
    return includeSources ? Boolean(refreshedBootstrap) : allCollectionsRefreshed;
  }, [client, commitWorkspaceBootstrap]);

  const loadMoreDocuments = useCallback(async () => {
    if (loadingMoreDocuments || documents.length >= documentTotal) return;
    setLoadingMoreDocuments(true);
    try {
      const result = await client.listDocuments({
        limit: 500,
        offset: documents.length,
      });
      setDocuments((current) => uniqueDocuments([...current, ...result.items]));
      setDocumentTotal((current) =>
        Number.isFinite(result.total)
          ? result.total
          : Math.max(current, documents.length + result.items.length),
      );
    } catch (error) {
      showToast(errorMessage(error, "More documents could not be loaded"), "error");
    } finally {
      setLoadingMoreDocuments(false);
    }
  }, [client, documentTotal, documents.length, loadingMoreDocuments, showToast]);

  useEffect(() => {
    if (loadState.status !== "ready") return undefined;
    let controller: AbortController | undefined;
    function revalidatePrincipalContext() {
      if (document.visibilityState === "hidden") return;
      controller?.abort();
      controller = new AbortController();
      const currentController = controller;
      void refreshKnowledgeCollections({
        includeSources: true,
        signal: currentController.signal,
      }).then((refreshed) => {
        if (refreshed && !currentController.signal.aborted) {
          setRouteRevalidationEpoch((current) => current + 1);
        }
      });
    }
    window.addEventListener("focus", revalidatePrincipalContext);
    document.addEventListener("visibilitychange", revalidatePrincipalContext);
    return () => {
      controller?.abort();
      window.removeEventListener("focus", revalidatePrincipalContext);
      document.removeEventListener("visibilitychange", revalidatePrincipalContext);
    };
  }, [loadState.status, refreshKnowledgeCollections]);

  const clearSucceededSyncResponses = useCallback((responses: SourceSyncResponse[]) => {
    setSyncState((current) => {
      const next = { ...current };
      let changed = false;
      for (const response of responses) {
        const run = response.syncRun;
        if (run.status !== "succeeded") continue;
        const sourceId = response.source.id || run.sourceId;
        if (!sourceId) continue;
        const currentState = current[sourceId];
        if (!currentState) continue;
        if (currentState.runId && currentState.runId !== run.id) continue;
        delete next[sourceId];
        changed = true;
      }
      return changed ? next : current;
    });
  }, []);

  const pollSyncRun = useCallback((source: KnowledgeSource, run: SyncRunDescriptor) => {
    const sourceId = source.id || run.sourceId;
    if (!run.id || !sourceId || !isActiveSyncStatus(run.status)) return;
    const activeRun = run;
    const activeSourceId = sourceId;
    const runId = run.id;

    const existingPoll = syncPollControllers.current.get(activeSourceId);
    if (
      existingPoll
      && existingPoll.runId === runId
      && !existingPoll.controller.signal.aborted
    ) return;
    if (
      existingPoll
      && !existingPoll.controller.signal.aborted
      && isDemonstrablyOlderSyncRun(activeRun, existingPoll.runId, existingPoll.createdAt)
    ) return;
    if (existingPoll) {
      existingPoll.controller.abort();
      syncPollControllers.current.delete(activeSourceId);
    }
    const controller = new AbortController();
    syncPollControllers.current.set(activeSourceId, {
      controller,
      runId,
      createdAt: activeRun.createdAt,
    });

    function ownsPoll() {
      const currentPoll = syncPollControllers.current.get(activeSourceId);
      return !controller.signal.aborted
        && currentPoll?.controller === controller
        && currentPoll?.runId === runId;
    }

    function updateRunState(
      update: (current: SourceSyncUiState) => SourceSyncUiState,
    ) {
      if (!ownsPoll()) return;
      setSyncState((current) => {
        if (!ownsPoll()) return current;
        const currentState = current[activeSourceId];
        if (currentState?.runId && currentState.runId !== runId) return current;
        return {
          ...current,
          [activeSourceId]: update(currentState || {}),
        };
      });
    }

    void (async () => {
      let failures = 0;
      let pollDelayMillis = SYNC_POLL_INTERVAL_MILLIS;
      while (ownsPoll()) {
        if (!(await waitForPoll(pollDelayMillis, controller.signal))) return;
        try {
          const currentRun = await client.getSyncRun(runId, {
            signal: controller.signal,
          });
          if (!ownsPoll()) return;
          failures = 0;
          pollDelayMillis = SYNC_POLL_INTERVAL_MILLIS;
          const status = currentRun.status;
          const failureStage = currentRun.failureStage;
          const failureCode = currentRun.failureCode;
          updateRunState(() => ({
            pending: false,
            runId,
            createdAt: activeRun.createdAt || currentRun.createdAt,
            status,
            ...(failureStage ? { failureStage } : {}),
            ...(failureCode ? { failureCode } : {}),
            pollPaused: false,
            error:
              isUnsuccessfulSyncStatus(status)
                ? syncFailureMessage(syncFailureDetails(failureCode, failureStage))
                : "",
          }));
          if (!isActiveSyncStatus(status)) {
            const sourcesRefreshed = await refreshKnowledgeCollections({
              includeSources: true,
              signal: controller.signal,
            });
            if (!ownsPoll()) return;
            if (status === "succeeded" && sourcesRefreshed) {
              clearSucceededSyncResponses([{
                source,
                syncRun: currentRun,
              }]);
            }
            if (isUnsuccessfulSyncStatus(status)) {
              showToast(
                syncFailureMessage(syncFailureDetails(failureCode, failureStage)),
                "error",
              );
            }
            return;
          }
        } catch (failure) {
          if (errorName(failure) === "AbortError" || !ownsPoll()) return;
          failures += 1;
          pollDelayMillis = Math.min(
            SYNC_POLL_INTERVAL_MILLIS * (2 ** Math.min(failures, 4)),
            SYNC_POLL_MAX_RETRY_DELAY_MILLIS,
          );
          if (failures >= SYNC_POLL_FAILURE_NOTICE_THRESHOLD) {
            updateRunState((currentState) => ({
              ...currentState,
              pending: false,
              runId,
              status: isActiveRunStatus(currentState.status)
                ? currentState.status
                : activeRun.status,
              pollPaused: true,
              error: "Automatic status refresh is retrying; synchronization is still treated as active.",
            }));
          }
        }
      }
    })().finally(() => {
      if (syncPollControllers.current.get(activeSourceId)?.controller === controller) {
        syncPollControllers.current.delete(activeSourceId);
      }
    });
  }, [clearSucceededSyncResponses, client, refreshKnowledgeCollections, showToast]);

  const recordSyncResponses = useCallback((responses: SourceSyncResponse[]) => {
    const acceptedResponses = responses.filter((response) => {
      const run = response.syncRun;
      const sourceId = response.source.id || run.sourceId;
      if (!run.id || !sourceId) return true;
      const activePoll = syncPollControllers.current.get(sourceId);
      const currentState = syncStateRef.current[sourceId];
      const existingRunId = activePoll?.runId || currentState?.runId;
      const existingCreatedAt = activePoll?.createdAt || currentState?.createdAt;
      return !isDemonstrablyOlderSyncRun(run, existingRunId, existingCreatedAt);
    });
    const nextSources = acceptedResponses.map((response) => response.source);
    if (nextSources.length > 0) {
      setSources((current) => mergeSourceViews(current, nextSources));
    }
    setSyncState((current) => {
      const next = { ...current };
      for (const response of acceptedResponses) {
        const sourceId = response.source.id || response.syncRun.sourceId;
        if (!sourceId) continue;
        const currentState = next[sourceId];
        if (isDemonstrablyOlderSyncRun(
          response.syncRun,
          currentState?.runId,
          currentState?.createdAt,
        )) continue;
        const status = response.syncRun.status;
        const failureStage = response.syncRun.failureStage || response.source.lastErrorStage;
        const failureCode = response.syncRun.failureCode || response.source.lastErrorCode;
        next[sourceId] = {
          pending: false,
          runId: response.syncRun.id,
          createdAt: response.syncRun.createdAt,
          status,
          ...(failureStage ? { failureStage } : {}),
          ...(failureCode ? { failureCode } : {}),
          pollPaused: false,
          error: isUnsuccessfulSyncStatus(status)
            ? syncFailureMessage(syncFailureDetails(failureCode, failureStage))
            : "",
        };
      }
      return next;
    });
    acceptedResponses.forEach(({ source, syncRun }) => pollSyncRun(source, syncRun));
  }, [pollSyncRun]);

  useEffect(() => {
    if (routeRevalidationEpoch === 0) return;
    const currentSources = sourcesRef.current;
    const currentSyncState = syncStateRef.current;
    const terminalSources = new Map<
      string,
      { source: KnowledgeSource; sourceStatus: SourceStatus }
    >();

    for (const source of currentSources) {
      const state = currentSyncState[source.id];
      const stateStatus = state?.status;
      if (!state?.runId || !state.createdAt || !isActiveRunStatus(stateStatus)) continue;
      const sourceStatus = source.health || source.status;
      if (isSyncInProgressStatus(sourceStatus)) {
        pollSyncRun(source, {
          id: state.runId,
          sourceId: source.id,
          status: stateStatus,
          createdAt: state.createdAt,
        });
      } else {
        terminalSources.set(source.id, { source, sourceStatus });
      }
    }

    if (terminalSources.size > 0) {
      setSyncState((current) => {
        const next = { ...current };
        for (const [sourceId, { source, sourceStatus }] of terminalSources) {
          const state = current[sourceId];
          if (!state || !isActiveRunStatus(state.status)) continue;
          const failureStage = source.lastErrorStage;
          const failureCode = source.lastErrorCode;
          next[sourceId] = {
            ...state,
            pending: false,
            status: sourceStatus,
            ...(failureStage ? { failureStage } : {}),
            ...(failureCode ? { failureCode } : {}),
            pollPaused: false,
            error: sourceStatus === "degraded"
              ? syncFailureMessage(syncFailureDetails(failureCode, failureStage))
              : "",
          };
        }
        return next;
      });
    }
  }, [pollSyncRun, routeRevalidationEpoch]);

  const selectDocument = useCallback(
    (id: string, view: RouteView = "page") => {
      setSearchOpen(false);
      setSearchQuery("");
      navigate(documentPath(id, view));
    },
    [navigate],
  );

  const askQuestion = useCallback(
    (
      question: string,
      nextScope: KnowledgeScope = scope,
      nextDetail: AnswerDetail = answerDetail,
    ) => {
      const normalizedQuestion = question?.trim();
      if (!normalizedQuestion) return;
      const normalizedDetail = normalizeAnswerDetail(nextDetail);
      setScope(nextScope);
      setAnswerDetail(normalizedDetail);
      setSearchOpen(false);
      setSearchQuery("");
      askSequence.current += 1;
      setPendingAsk({
        id: askSequence.current,
        question: normalizedQuestion,
        scope: nextScope,
        detail: normalizedDetail,
      });
      navigate(buildAskPath());
    },
    [answerDetail, navigate, scope],
  );

  const createPage = useCallback(async (
    question: string,
    nextScope: KnowledgeScope = scope,
    nextDetail: AnswerDetail = pageAnswerDetail,
  ) => {
    const normalizedQuestion = question?.trim();
    if (!normalizedQuestion || pageCreateState.status === "loading") return;
    const normalizedDetail = normalizeAnswerDetail(nextDetail);

    pageCreateController.current?.abort();
    const controller = new AbortController();
    const startingPrincipalRevision = principalRevisionRef.current;
    pageCreateController.current = controller;
    setScope(nextScope);
    setPageAnswerDetail(normalizedDetail);
    setPageCreateState({ status: "loading" });

    try {
      const page = await client.createPage(
        { question: normalizedQuestion, scope: nextScope, detail: normalizedDetail },
        { signal: controller.signal },
      );
      if (
        controller.signal.aborted ||
        principalRevisionRef.current !== startingPrincipalRevision
      ) {
        controller.abort();
        return;
      }
      setPagesState((current) => ({
        status: "ready",
        items: [page, ...current.items.filter((item) => item.id !== page.id)],
      }));
      setPageCreateState({ status: "idle" });
      navigate(pagePath(page.id), { replace: true });
    } catch (error) {
      if (errorName(error) !== "AbortError" && !controller.signal.aborted) {
        setPageCreateState({
          status: "error",
          error: errorMessage(error, "The page could not be created."),
        });
      }
    } finally {
      if (pageCreateController.current === controller) {
        pageCreateController.current = null;
      }
    }
  }, [client, navigate, pageAnswerDetail, pageCreateState.status, scope]);

  useEffect(() => {
    if (route.name === "page-new") return;
    pageCreateController.current?.abort();
    pageCreateController.current = null;
    setPageCreateState({ status: "idle" });
  }, [route.name]);

  useEffect(() => {
    if (route.name === "ask" && route.canonicalize) {
      navigate(buildAskPath(), { replace: true });
      return undefined;
    }
    if (loadState.status !== "ready") return undefined;
    const controller = new AbortController();

    async function loadRouteData() {
      if (route.name === "document") {
        setRouteState({ key: route.key, status: "loading" });
        try {
          const result = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setRouteState({ key: route.key, status: "ready", data: result });
        } catch (error) {
          if (errorName(error) !== "AbortError") {
            setRouteState({
              key: route.key,
              status: "error",
              error: errorMessage(error, "The document could not be loaded."),
            });
          }
        }
        return;
      }

      if (route.name === "project") {
        setRouteState({ key: route.key, status: "loading" });
        try {
          const result = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setRouteState({ key: route.key, status: "ready", data: result });
        } catch (error) {
          if (errorName(error) !== "AbortError") {
            setRouteState({
              key: route.key,
              status: "error",
              error: errorMessage(error, "The project could not be loaded."),
            });
          }
        }
        return;
      }

      if (route.name === "answer") {
        setRouteState({ key: route.key, status: "loading" });
        try {
          const answer = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setScope(answer.scope);
          setAnswerDetail(answer.detail);
          setRouteState({ key: route.key, status: "ready", data: answer });
        } catch (error) {
          if (errorName(error) !== "AbortError") {
            setRouteState({
              key: route.key,
              status: "error",
              error: errorMessage(error, "The answer could not be loaded."),
            });
          }
        }
        return;
      }

      if (route.name === "page") {
        setRouteState({ key: route.key, status: "loading" });
        try {
          const page = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setScope(page.scope);
          setAnswerDetail(page.detail);
          setRouteState({ key: route.key, status: "ready", data: page });
        } catch (error) {
          if (errorName(error) !== "AbortError") {
            setRouteState({
              key: route.key,
              status: "error",
              error: errorMessage(error, "The page could not be loaded."),
            });
          }
        }
        return;
      }

      if (route.name === "ask") return;

      setRouteState({ key: route.key, status: "idle" });
    }

    void loadRouteData();
    return () => controller.abort();
  }, [client, loadState.status, navigate, route, routeRevalidationEpoch, workspaceEpoch]);

  useEffect(() => {
    if (route.name !== "ask" || !pendingAsk || loadState.status !== "ready") {
      return undefined;
    }
    const request = pendingAsk;
    const controller = new AbortController();
    setScope(request.scope);
    setAnswerDetail(request.detail);
    setRouteState({ key: route.key, status: "loading" });

    async function prepareAnswer() {
      try {
        const answer = await client.ask(
          { question: request.question, scope: request.scope, detail: request.detail },
          { signal: controller.signal },
        );
        if (controller.signal.aborted) return;
        setPendingAsk((current) => (current?.id === request.id ? null : current));
        navigate(answerPath(answer.id), { replace: true });
      } catch (error) {
        if (errorName(error) !== "AbortError") {
          setRouteState({
            key: route.key,
            status: "error",
            error: errorMessage(error, "The answer could not be prepared."),
          });
        }
      }
    }

    void prepareAnswer();
    return () => controller.abort();
  }, [client, loadState.status, navigate, pendingAsk, route.key, route.name]);

  useEffect(() => {
    if (route.name !== "ask" && pendingAsk) setPendingAsk(null);
  }, [pendingAsk, route.name]);

  const closeConnectDialog = useCallback(() => {
    connectRequestController.current?.abort();
    connectRequestController.current = null;
    setConnectTarget(null);
  }, []);

  const openConnectDialog = useCallback((target: ConnectTarget) => {
    closeConnectDialog();
    setSearchOpen(false);
    setSourceTarget(null);
    setConnectTarget(target);
  }, [closeConnectDialog]);

  const openSearch = useCallback(() => {
    setSidebarOpen(false);
    closeConnectDialog();
    setSourceTarget(null);
    setSearchOpen(true);
  }, [closeConnectDialog]);

  const closeSidebar = useCallback(() => setSidebarOpen(false), []);

  useEffect(() => {
    function handleGlobalKeydown(event: KeyboardEvent) {
      if (connectTarget || sourceTarget) return;
      const target = event.target;
      const typing =
        target instanceof HTMLInputElement ||
        target instanceof HTMLTextAreaElement ||
        target instanceof HTMLSelectElement;
      if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === "k") {
        event.preventDefault();
        openSearch();
      } else if (!typing && event.key === "/") {
        event.preventDefault();
        openSearch();
      }
    }
    window.addEventListener("keydown", handleGlobalKeydown);
    return () => window.removeEventListener("keydown", handleGlobalKeydown);
  }, [connectTarget, openSearch, sourceTarget]);

  function navigateSection(section: SidebarSection) {
    const paths: Record<SidebarSection, string> = {
      ask: "/",
      pages: "/pages",
      browse: "/browse",
      projects: "/projects",
      sources: "/sources",
    };
    navigate(paths[section] || "/");
  }

  useEffect(() => {
    if (previousRouteKeyRef.current === route.key) return;
    previousRouteKeyRef.current = route.key;
    const frame = window.requestAnimationFrame?.(() => {
      mainContentRef.current?.focus({ preventScroll: true });
    });
    return () => {
      if (frame !== undefined) window.cancelAnimationFrame?.(frame);
    };
  }, [route.key]);

  async function syncSource(sourceId: string) {
    if (!sourceManagementAllowed) {
      showToast("Source management is unavailable for this session", "warning");
      return;
    }
    setSyncState((current) => ({
      ...current,
      [sourceId]: { ...(current[sourceId] || {}), pending: true, error: "" },
    }));
    const controller = new AbortController();
    const startingPrincipalRevision = principalRevisionRef.current;
    managementRequestControllers.current.add(controller);
    try {
      const result = await client.syncSource(sourceId, { signal: controller.signal });
      if (principalRevisionRef.current !== startingPrincipalRevision) controller.abort();
      controller.signal.throwIfAborted();
      recordSyncResponses([result]);
      const status = result.syncRun.status;
      if (!isActiveSyncStatus(status)) {
        const sourcesRefreshed = await refreshKnowledgeCollections({
          includeSources: true,
          signal: controller.signal,
        });
        controller.signal.throwIfAborted();
        if (status === "succeeded" && sourcesRefreshed) {
          clearSucceededSyncResponses([result]);
        }
      }
      if (isUnsuccessfulSyncStatus(status)) {
        showToast(syncFailureMessage(result.syncRun), "error");
      } else if (isActiveSyncStatus(status)) {
        showToast(`Source synchronization ${status}`);
      } else {
        showToast("Source synchronization completed");
      }
    } catch (error) {
      if (errorName(error) === "AbortError" || controller.signal.aborted) return;
      const message = errorMessage(error, "Source sync could not be started.");
      setSyncState((current) => ({
        ...current,
        [sourceId]: { pending: false, error: message },
      }));
      showToast(message, "error");
    } finally {
      managementRequestControllers.current.delete(controller);
    }
  }

  async function submitSourceManagement({
    intent,
    request,
    sourceId,
    type,
  }: SourceDialogSubmission) {
    if (!sourceManagementAllowed) {
      throw new Error("Source management is unavailable for this session.");
    }
    connectRequestController.current?.abort();
    const controller = new AbortController();
    const startingPrincipalRevision = principalRevisionRef.current;
    connectRequestController.current = controller;
    managementRequestControllers.current.add(controller);

    function assertCurrentPrincipalContext() {
      if (principalRevisionRef.current !== startingPrincipalRevision) controller.abort();
      controller.signal.throwIfAborted();
    }

    try {
      if (intent === "access") {
        if (!sourceId) throw new Error("Select a source before updating access.");
        if (!isSourceAccessRequest(request)) {
          throw new Error("The source access request is invalid.");
        }
        const updated = await client.updateSourceAccess(sourceId, request, {
          signal: controller.signal,
        });
        assertCurrentPrincipalContext();
        setSources((current) => mergeSourceViews(current, [updated]));
        const refreshed = await refreshKnowledgeCollections({
          includeSources: true,
          signal: controller.signal,
        });
        assertCurrentPrincipalContext();
        showToast(
          refreshed
            ? "Source read access updated"
            : "Source access updated; evidence refresh is temporarily unavailable",
          refreshed ? "success" : "warning",
        );
        return;
      }

      let responses: SourceSyncResponse[];
      if (type === "repository") {
        if (!isRepositorySourceRequest(request)) {
          throw new Error("The repository source request is invalid.");
        }
        responses = [await client.createRepositorySource(request, { signal: controller.signal })];
      } else if (type === "slack") {
        if (!isSlackSourceRequest(request)) {
          throw new Error("The Slack source request is invalid.");
        }
        responses = (await client.createSlackSources(request, { signal: controller.signal })).sources;
      } else if (type === "confluence") {
        if (!isConfluenceSourceRequest(request)) {
          throw new Error("The Confluence source request is invalid.");
        }
        responses = (await client.createConfluenceSources(request, { signal: controller.signal })).sources;
      } else if (type === "jira") {
        if (!isJiraSourceRequest(request)) {
          throw new Error("The Jira source request is invalid.");
        }
        responses = (await client.createJiraSources(request, { signal: controller.signal })).sources;
      } else {
        throw new Error("Select a supported source type.");
      }
      assertCurrentPrincipalContext();
      if (responses.length === 0) {
        throw new Error("The connector returned no source records.");
      }

      recordSyncResponses(responses);
      const refreshed = await refreshKnowledgeCollections({
        includeSources: true,
        signal: controller.signal,
      });
      assertCurrentPrincipalContext();
      if (refreshed) clearSucceededSyncResponses(responses);
      const failed = responses.filter(
        (response) => response.syncRun.status === "failed",
      );
      if (failed.length > 0) {
        const names = failed.map((response) => response.source.name);
        throw new Error(
          names.length > 0
            ? `Connected ${names.join(", ")}, but initial synchronization failed.`
            : "The source was connected, but initial synchronization failed.",
        );
      }
      const activeStatus = responses
        .map((response) => response.syncRun.status)
        .find(isActiveSyncStatus);
      const sourceLabel = responses.length === 1 ? "Source" : `${responses.length} sources`;
      let message = `${sourceLabel} connected; evidence refresh is temporarily unavailable`;
      if (activeStatus) {
        message = `${sourceLabel} connected; synchronization ${activeStatus}`;
      } else if (refreshed) {
        message = `${sourceLabel} connected and synchronized`;
      }
      showToast(message);
    } finally {
      managementRequestControllers.current.delete(controller);
      if (connectRequestController.current === controller) {
        connectRequestController.current = null;
      }
    }
  }

  if (loadState.status === "loading") {
    return (
      <div className="bootstrap-shell">
        <StatePanel
          description="Loading projects, sources, and permission-filtered evidence…"
          kind="loading"
          title="Preparing the knowledge workspace"
        />
      </div>
    );
  }

  if (loadState.status === "error") {
    return (
      <div className="bootstrap-shell">
        <StatePanel
          description={loadState.error}
          kind="error"
          onAction={() => void loadBootstrap()}
          title="Knowledge is unavailable"
        />
      </div>
    );
  }

  if (!bootstrap) return null;

  const routeDataCurrent: RouteState = routeState.key === route.key ? routeState : {
    key: route.key,
    status: "loading",
  };
  const sourcesNeedReview = sources.some(
    (source) => source.health !== "healthy",
  );

  let content: ReactNode;
  if (route.name === "home") {
    content = (
      <HomePage
        answerDetail={answerDetail}
        onAsk={askQuestion}
        onAnswerDetailChange={setAnswerDetail}
        onCreatePage={() => navigate("/pages/new")}
        onOpenPage={(id) => navigate(pagePath(id))}
        onRetryPages={() => void loadPages()}
        onScopeChange={setScope}
        pages={pagesState.items}
        pagesError={pagesState.status === "error" ? pagesState.error : ""}
        pagesStatus={pagesState.status}
        scope={scope}
        scopes={scopes}
        suggestedQuestions={bootstrap.suggestedQuestions}
        workspace={bootstrap.workspace}
      />
    );
  } else if (route.name === "pages") {
    content = (
      <PagesPage
        error={pagesState.status === "error" ? pagesState.error : ""}
        onCreatePage={() => navigate("/pages/new")}
        onOpenPage={(id) => navigate(pagePath(id))}
        onRetry={() => void loadPages()}
        pages={pagesState.items}
        status={pagesState.status === "idle" ? "ready" : pagesState.status}
      />
    );
  } else if (route.name === "page-new") {
    content = (
      <CreatePagePage
        answerDetail={pageAnswerDetail}
        disabled={runtimeMode === "local-fallback"}
        error={pageCreateState.status === "error" ? pageCreateState.error : ""}
        onCreate={createPage}
        onAnswerDetailChange={setPageAnswerDetail}
        onScopeChange={setScope}
        pending={pageCreateState.status === "loading"}
        scope={scope}
        scopes={scopes}
      />
    );
  } else if (route.name === "browse") {
    content = (
      <CatalogPage
        documents={documents}
        kind={isCatalogKind(route.kind) ? route.kind : "knowledge"}
        loadingMore={loadingMoreDocuments}
        onKindChange={(kind) =>
          navigate(kind === "knowledge" ? "/browse" : `/browse/${encodeURIComponent(kind)}`)
        }
        onLoadMore={() => void loadMoreDocuments()}
        onSelectDocument={selectDocument}
        total={documentTotal}
      />
    );
  } else if (route.name === "projects") {
    content = (
      <ProjectsPage
        onAsk={askQuestion}
        onOpenProject={(id) => navigate(`/projects/${encodeURIComponent(id)}`)}
        projects={userProjects}
      />
    );
  } else if (route.name === "sources") {
    content = (
      <SourcesPage
        canManageSources={sourceManagementAllowed}
        onAskSource={(source) =>
          askQuestion("What knowledge is available from this source?", {
            type: "source",
            id: source.id,
            label: source.name,
          })
        }
        onConnect={() => {
          openConnectDialog({ intent: "connect" });
        }}
        onManageAccess={(source) => {
          openConnectDialog({ intent: "access", source });
        }}
        onSync={syncSource}
        runtimeMode={runtimeMode}
        sources={sources}
        syncState={syncState}
      />
    );
  } else if (route.name === "ask") {
    content = (
      <AskPage
        {...(bootstrap.runtime?.answerSynthesis
          ? { answerSynthesis: bootstrap.runtime.answerSynthesis }
          : {})}
        answerDetail={pendingAsk?.detail || answerDetail}
        error={routeDataCurrent.status === "error" ? routeDataCurrent.error : ""}
        loading={Boolean(pendingAsk) && routeDataCurrent.status !== "error"}
        onAsk={askQuestion}
        onAnswerDetailChange={setAnswerDetail}
        onScopeChange={setScope}
        question={pendingAsk?.question || ""}
        scope={pendingAsk?.scope || scope}
        scopes={scopes}
        suggestedQuestions={bootstrap.suggestedQuestions}
      />
    );
  } else if (route.name === "document") {
    if (routeDataCurrent.status === "error") {
      content = (
        <StatePanel
          actionLabel="Back to browse"
          description={routeDataCurrent.error}
          kind="error"
          onAction={() => navigate("/browse")}
          title="Document unavailable"
        />
      );
    } else if (routeDataCurrent.status !== "ready") {
      content = <StatePanel description="Loading source evidence and relationships…" kind="loading" title="Opening document" />;
    } else if (!isDocumentRouteData(routeDataCurrent.data)) {
      content = (
        <StatePanel
          description="The document response did not match the expected contract."
          kind="error"
          title="Document unavailable"
        />
      );
    } else {
      const { document, related = [] } = routeDataCurrent.data;
      const documentScope: KnowledgeScope = {
        type: "document",
        id: document.id,
        label: document.title,
      };
      const documentScopes = [documentScope, ...scopes];
      const sourceLocator = document.sourceLocator;
      const documentSource = sources.find((source) => source.id === document.sourceId);
      const agentSourceAction: AgentSourceActionProps = sourceLocator
        ? {
            sourceLocator,
            onOpenSourceLocator: () => setSourceTarget({
              intent: "source",
              locator: sourceLocator,
              title: document.title,
            }),
            onOpenSource: () => navigate("/sources"),
          }
        : { onOpenSource: () => navigate("/sources") };
      content = route.view === "agent" ? (
        <AgentView
          {...agentSourceAction}
          canonicalPath={documentPath(document.id)}
          subject={document}
          json={serializeAgentJson({ document, related })}
          markdown={serializeDocumentMarkdown(document, related)}
          onCopied={showToast}
          onShowPage={() => navigate(documentPath(document.id))}
        />
      ) : (
        <DocumentPage
          answerDetail={answerDetail}
          document={document}
          onAsk={askQuestion}
          onAnswerDetailChange={setAnswerDetail}
          onBack={() =>
            navigate(document.kind === "code" ? "/browse/code" : "/browse")
          }
          onOpenDocument={selectDocument}
          onOpenSourceLocator={setSourceTarget}
          onOpenSources={() => navigate("/sources")}
          onScopeChange={setScope}
          related={related}
          scope={documentScope}
          scopes={documentScopes}
          {...(documentSource ? { source: documentSource } : {})}
        />
      );
    }
  } else if (route.name === "project") {
    if (routeDataCurrent.status === "error") {
      content = (
        <StatePanel
          actionLabel="Back to projects"
          description={routeDataCurrent.error}
          kind="error"
          onAction={() => navigate("/projects")}
          title="Project unavailable"
        />
      );
    } else if (routeDataCurrent.status !== "ready") {
      content = <StatePanel description="Loading project scope and included evidence…" kind="loading" title="Opening project" />;
    } else if (!isProjectRouteData(routeDataCurrent.data)) {
      content = (
        <StatePanel
          description="The project response did not match the expected contract."
          kind="error"
          title="Project unavailable"
        />
      );
    } else {
      content = (
        <ProjectPage
          answerDetail={answerDetail}
          onAsk={askQuestion}
          onAnswerDetailChange={setAnswerDetail}
          onBack={() => navigate("/projects")}
          onOpenDocument={selectDocument}
          onScopeChange={setScope}
          project={routeDataCurrent.data}
          scopes={scopes}
        />
      );
    }
  } else if (route.name === "answer") {
    if (routeDataCurrent.status === "error") {
      content = (
        <StatePanel
          actionLabel="Ask a new question"
          description={routeDataCurrent.error}
          kind="error"
          onAction={() => navigate(buildAskPath())}
          title="Answer unavailable"
        />
      );
    } else if (routeDataCurrent.status !== "ready") {
      content = <StatePanel description="Loading the answer and its evidence…" kind="loading" title="Opening answer" />;
    } else if (!isAnswerRouteData(routeDataCurrent.data)) {
      content = (
        <StatePanel
          description="The answer response did not match the expected contract."
          kind="error"
          title="Answer unavailable"
        />
      );
    } else {
      const answer = routeDataCurrent.data;
      const answerScopes = [
        answer.scope,
        ...scopes.filter((item) => scopeKey(item) !== scopeKey(answer.scope)),
      ];
      content = route.view === "agent" ? (
        <AgentView
          canonicalPath={answerPath(answer.id)}
          subject={{ ...answer, title: answer.question }}
          json={serializeAgentJson(answer)}
          markdown={serializeAnswerMarkdown(answer)}
          onCopied={showToast}
          onOpenSource={() => navigate("/sources")}
          onShowPage={() => navigate(answerPath(answer.id))}
        />
      ) : (
        <AnswerPage
          answer={answer}
          answerDetail={answerDetail}
          key={answer.id}
          onAsk={askQuestion}
          onAnswerDetailChange={setAnswerDetail}
          onFeedback={async (rating) => {
            await client.sendFeedback(answer.id, { rating });
          }}
          onOpenCitation={(citation) => {
            if (citation.documentId) {
              selectDocument(citation.documentId);
            } else if (isSafeSourceLocator(citation.locator)) {
              setSourceTarget({
                intent: "reference",
                locator: citation.locator,
                title: citation.title,
              });
            }
          }}
          onOpenDocument={selectDocument}
          onScopeChange={setScope}
          scope={scope}
          scopes={answerScopes}
        />
      );
    }
  } else if (route.name === "page") {
    if (routeDataCurrent.status === "error") {
      content = (
        <StatePanel
          actionLabel="Back to pages"
          description={routeDataCurrent.error}
          kind="error"
          onAction={() => navigate("/pages")}
          title="Page unavailable"
        />
      );
    } else if (routeDataCurrent.status !== "ready") {
      content = (
        <StatePanel
          description="Rechecking access to the page and its supporting evidence…"
          kind="loading"
          title="Opening page"
        />
      );
    } else if (!isPageRouteData(routeDataCurrent.data)) {
      content = (
        <StatePanel
          description="The page response did not match the expected contract."
          kind="error"
          title="Page unavailable"
        />
      );
    } else {
      content = (
        <KnowledgePage
          onOpenCitation={(citation) => {
            if (citation.documentId) {
              selectDocument(citation.documentId);
            } else if (isSafeSourceLocator(citation.locator)) {
              setSourceTarget({
                intent: "reference",
                locator: citation.locator,
                title: citation.title,
              });
            }
          }}
          onOpenDocument={selectDocument}
          page={routeDataCurrent.data}
        />
      );
    }
  } else {
    content = (
      <StatePanel
        actionLabel="Return home"
        description={`No knowledge screen matches ${route.path || "this address"}.`}
        kind="empty"
        onAction={() => navigate("/")}
        title="Page not found"
      />
    );
  }

  return (
    <div
      className="app-shell"
      key={`${principalContextRevision || "unversioned"}:${workspaceEpoch}`}
    >
      <a className="skip-link" href="#main-content">Skip to content</a>
      <Sidebar
        activeSection={activeSection(route)}
        brand={brand}
        hasProjects={userProjects.length > 0}
        isOpen={sidebarOpen}
        onClose={closeSidebar}
        onNavigate={navigateSection}
        runtimeMode={runtimeMode}
        sourcesNeedReview={sourcesNeedReview}
        workspaceName={bootstrap.workspace.name}
      />
      <section className="workspace" inert={sidebarOpen}>
        <TopBar
          onOpenAdmin={() => navigate("/sources")}
          onOpenNavigation={() => setSidebarOpen(true)}
          onOpenSearch={openSearch}
          status={
            runtimeMode === "local-fallback"
              ? "Service offline"
              : sourcesNeedReview
                ? "Sources need attention"
                : "Knowledge current"
          }
        />
        <div className="workspace-body">
          {runtimeMode === "local-fallback" ? (
            <div className="runtime-banner" role="status">
              <WarningCircle aria-hidden="true" size={17} />
              <span>
                <strong>Local evidence mode.</strong> {bootstrap.runtime?.warning}
              </span>
            </div>
          ) : null}
          <div
            className="workspace-content"
            id="main-content"
            ref={mainContentRef}
            tabIndex={-1}
          >
            {content}
          </div>
        </div>
      </section>

      <SearchDialog
        error={retrievalSearch.status === "error" ? retrievalSearch.error : ""}
        isOpen={searchOpen}
        loading={retrievalSearch.status === "loading"}
        onAsk={(question) => askQuestion(question, scope)}
        onClose={() => setSearchOpen(false)}
        onQueryChange={setSearchQuery}
        onSelect={selectDocument}
        query={searchQuery}
        results={searchResults}
        scopeLabel={scope.label}
        workspaceName={bootstrap.workspace.name}
      />
      {connectTarget?.intent === "access" ? (
        <ConnectSourceDialog
          intent="access"
          isOpen
          onClose={closeConnectDialog}
          onSubmit={submitSourceManagement}
          projects={projects}
          source={connectTarget.source}
        />
      ) : connectTarget ? (
        <ConnectSourceDialog
          intent="connect"
          isOpen
          onClose={closeConnectDialog}
          onSubmit={submitSourceManagement}
          projects={projects}
        />
      ) : null}
      {sourceTarget ? (
        <SourceLocatorDialog
          intent={sourceTarget.intent}
          isOpen
          locator={sourceTarget.locator}
          onClose={() => setSourceTarget(null)}
          onCopied={showToast}
          title={sourceTarget.title}
        />
      ) : null}
      <Toast message={toast.message} tone={toast.tone} />
    </div>
  );
}

function searchFiltersForScope(scope: KnowledgeScope): SearchFilters {
  if (scope?.type === "project" && scope.id) return { projectIds: [scope.id] };
  if (scope?.type === "source" && scope.id) return { sourceIds: [scope.id] };
  return {};
}

function runtimeSearchUnavailable(
  bootstrap: KnowledgeBootstrap | null,
  client: KnowledgeClient,
): boolean {
  return bootstrap?.runtime?.mode === "local-fallback" || client.mode === "local-fallback";
}
