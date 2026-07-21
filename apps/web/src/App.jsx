import { WarningCircle } from "@phosphor-icons/react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { DEFAULT_ANSWER_DETAIL, normalizeAnswerDetail } from "./answer-detail.js";
import { knowledgeApi } from "./api-client.js";
import { normalizeBootstrap } from "./contracts.js";
import { brandConfig } from "./branding.js";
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
} from "./knowledge-utils.js";
import { isSafeSourceLocator } from "./source-locator.js";
import {
  bootstrapPrincipalContextRevision,
  reconcilePrincipalContext,
} from "./principal-context.js";
import {
  answerPath,
  buildAskPath,
  documentPath,
  pagePath,
  useHistoryRouter,
} from "./router.js";
import { loadPermissionBearingRoute } from "./route-data.js";
import { AgentView } from "./components/AgentView.jsx";
import { AnswerPage } from "./components/AnswerPage.jsx";
import { AskPage } from "./components/AskPage.jsx";
import { CatalogPage } from "./components/CatalogPage.jsx";
import { ConnectSourceDialog } from "./components/ConnectSourceDialog.jsx";
import { DocumentPage } from "./components/DocumentPage.jsx";
import { SourceLocatorDialog } from "./components/SourceLocatorDialog.jsx";
import { HomePage } from "./components/HomePage.jsx";
import {
  CreatePagePage,
  KnowledgePage,
  PagesPage,
} from "./components/PagesPage.jsx";
import { ProjectPage, ProjectsPage } from "./components/ProjectsPage.jsx";
import { SearchDialog } from "./components/SearchDialog.jsx";
import { Sidebar } from "./components/Sidebar.jsx";
import { SourcesPage } from "./components/SourcesPage.jsx";
import { StatePanel } from "./components/StatePanel.jsx";
import { Toast } from "./components/Toast.jsx";
import { TopBar } from "./components/TopBar.jsx";

function initialLoadState(initialBootstrap) {
  if (!initialBootstrap) return { status: "loading", data: null, error: "" };
  return {
    status: "ready",
    data: normalizeBootstrap(initialBootstrap),
    error: "",
  };
}

function activeSection(route) {
  if (["home", "ask", "answer"].includes(route.name)) return "ask";
  if (["pages", "page-new", "page"].includes(route.name)) return "pages";
  if (route.name === "project" || route.name === "projects") return "projects";
  if (route.name === "sources") return "sources";
  return "browse";
}

function requestPageList(client, options = {}) {
  return typeof client.listPages === "function"
    ? client.listPages(options)
    : Promise.resolve({ items: [] });
}

function uniqueDocuments(values) {
  const seen = new Set();
  return values.filter((document) => {
    if (!document || seen.has(document.id)) return false;
    seen.add(document.id);
    return true;
  });
}

function mergeSourceViews(current, incoming) {
  const replacements = new Map(incoming.map((source) => [source.id, source]));
  const merged = current.map((source) => {
    const replacement = replacements.get(source.id);
    replacements.delete(source.id);
    return replacement ? { ...source, ...replacement } : source;
  });
  return [...merged, ...replacements.values()];
}

function waitForPoll(milliseconds, signal) {
  return new Promise((resolve) => {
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

function isDemonstrablyOlderSyncRun(incomingRun, existingRunId, existingCreatedAt) {
  if (!incomingRun?.id || !existingRunId || incomingRun.id === existingRunId) return false;
  const incomingTime = Date.parse(incomingRun.createdAt);
  const existingTime = Date.parse(existingCreatedAt);
  return Number.isFinite(incomingTime)
    && Number.isFinite(existingTime)
    && incomingTime < existingTime;
}

export function App({ brand = brandConfig, client = knowledgeApi, initialBootstrap = null }) {
  const { navigate, route } = useHistoryRouter();
  const [loadState, setLoadState] = useState(() => initialLoadState(initialBootstrap));
  const [documents, setDocuments] = useState(
    () => initialLoadState(initialBootstrap).data?.documents || [],
  );
  const [documentTotal, setDocumentTotal] = useState(
    () => {
      const data = initialLoadState(initialBootstrap).data;
      return Math.max(data?.stats?.documentCount || 0, data?.documents?.length || 0);
    },
  );
  const [loadingMoreDocuments, setLoadingMoreDocuments] = useState(false);
  const [projects, setProjects] = useState(
    () => initialLoadState(initialBootstrap).data?.projects || [],
  );
  const [sources, setSources] = useState(
    () => initialLoadState(initialBootstrap).data?.sources || [],
  );
  const [recentDocuments, setRecentDocuments] = useState(
    () => initialLoadState(initialBootstrap).data?.recentDocuments || [],
  );
  const [pagesState, setPagesState] = useState({
    status: "idle",
    items: [],
    error: "",
  });
  const [pageCreateState, setPageCreateState] = useState({
    status: "idle",
    error: "",
  });
  const [routeState, setRouteState] = useState({
    key: "",
    status: "idle",
    data: null,
    error: "",
  });
  const [scope, setScope] = useState({ type: "workspace", label: "All knowledge" });
  const [answerDetail, setAnswerDetail] = useState(DEFAULT_ANSWER_DETAIL);
  const [pendingAsk, setPendingAsk] = useState(null);
  const [searchOpen, setSearchOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState("");
  const [retrievalSearch, setRetrievalSearch] = useState({
    query: "",
    status: "idle",
    results: [],
    error: "",
  });
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [connectTarget, setConnectTarget] = useState(null);
  const [sourceTarget, setSourceTarget] = useState(null);
  const [toast, setToast] = useState({ message: "", tone: "success" });
  const [syncState, setSyncState] = useState({});
  const [routeRevalidationEpoch, setRouteRevalidationEpoch] = useState(0);
  const [workspaceEpoch, setWorkspaceEpoch] = useState(0);
  const askSequence = useRef(0);
  const principalRevisionRef = useRef(
    bootstrapPrincipalContextRevision(initialLoadState(initialBootstrap).data),
  );
  const connectRequestController = useRef(null);
  const pageCreateController = useRef(null);
  const managementRequestControllers = useRef(new Set());
  const toastTimer = useRef(null);
  const syncPollControllers = useRef(new Map());
  const mainContentRef = useRef(null);
  const previousRouteKeyRef = useRef(route.key);
  const sourcesRef = useRef(sources);
  const syncStateRef = useRef(syncState);
  sourcesRef.current = sources;
  syncStateRef.current = syncState;

  const bootstrap = loadState.data;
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
    setRecentDocuments([]);
    setPagesState({ status: "idle", items: [], error: "" });
    setPageCreateState({ status: "idle", error: "" });
    setRouteState({ key: "", status: "idle", data: null, error: "" });
    setScope({ type: "workspace", label: "All knowledge" });
    setAnswerDetail(DEFAULT_ANSWER_DETAIL);
    setPendingAsk(null);
    setSearchOpen(false);
    setSearchQuery("");
    setRetrievalSearch({ query: "", status: "idle", results: [], error: "" });
    setSidebarOpen(false);
    setConnectTarget(null);
    setSourceTarget(null);
    setToast({ message: "", tone: "success" });
    setSyncState({});
    setWorkspaceEpoch((current) => current + 1);
    navigate("/", { replace: true });
  }, [navigate]);

  const commitWorkspaceBootstrap = useCallback((
    nextBootstrap,
    nextDocuments,
    nextProjects,
    nextDocumentTotal,
    nextPages,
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
    setRecentDocuments(uniqueDocuments(nextBootstrap.recentDocuments).slice(0, 5));
    if (nextPages) {
      setPagesState({ status: "ready", items: nextPages, error: "" });
    }
    setLoadState({ status: "ready", data: normalized, error: "" });
    return transition.changed;
  }, [resetPermissionBearingUi]);

  const loadBootstrap = useCallback(async ({ signal } = {}) => {
    setLoadState({ status: "loading", data: null, error: "" });
    setPagesState((current) => ({ ...current, status: "loading", error: "" }));
    try {
      const nextBootstrap = await client.bootstrap({ signal });
      const [documentsResult, projectsResult, pagesResult] = await Promise.allSettled([
        client.listDocuments({ limit: 500 }, { signal }),
        client.listProjects({ signal }),
        requestPageList(client, { signal }),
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
          error: pagesResult.reason?.message || "Pages could not be loaded.",
        });
      }
    } catch (error) {
      if (error?.name === "AbortError") return;
      setLoadState({
        status: "error",
        data: null,
        error: error.message || "The knowledge workspace could not be loaded.",
      });
    }
  }, [client, commitWorkspaceBootstrap]);

  const loadPages = useCallback(async ({ signal } = {}) => {
    setPagesState((current) => ({ ...current, status: "loading", error: "" }));
    try {
      const result = await requestPageList(client, { signal });
      if (signal?.aborted) return;
      setPagesState({ status: "ready", items: result.items, error: "" });
    } catch (error) {
      if (error?.name === "AbortError") return;
      setPagesState({
        status: "error",
        items: [],
        error: error.message || "Pages could not be loaded.",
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
    if (!searchOpen || !query || runtimeSearchUnavailable(loadState.data, client)) {
      setRetrievalSearch({ query, status: "idle", results: [], error: "" });
      return undefined;
    }

    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      setRetrievalSearch({ query, status: "loading", results: [], error: "" });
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
            error: "",
          });
        }
      } catch (error) {
        if (error?.name !== "AbortError") {
          setRetrievalSearch({
            query,
            status: "error",
            results: [],
            error: error.message || "Knowledge search could not be completed.",
          });
        }
      }
    }, 180);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [client, loadState.data, scope, searchOpen, searchQuery]);

  const showToast = useCallback((message, tone = "success") => {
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

  const refreshKnowledgeCollections = useCallback(async ({ includeSources = false, signal } = {}) => {
    const requests = [
      client.listDocuments({ limit: 500 }, { signal }),
      client.listProjects({ signal }),
      requestPageList(client, { signal }),
    ];
    if (includeSources) requests.push(client.refreshBootstrap({ signal }));
    const [documentsResult, projectsResult, pagesResult, bootstrapResult] = await Promise.allSettled(requests);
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
      if (nextPages) setPagesState({ status: "ready", items: nextPages, error: "" });
      setLoadState((current) => {
        if (!current.data) return current;
        return {
          ...current,
          data: {
            ...current.data,
            documents: nextDocuments || current.data.documents,
            projects: nextProjects || current.data.projects,
          },
        };
      });
    }
    const allCollectionsRefreshed = [
      documentsResult,
      projectsResult,
      pagesResult,
      ...(bootstrapResult ? [bootstrapResult] : []),
    ].every((result) => result.status === "fulfilled");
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
      showToast(error.message || "More documents could not be loaded", "error");
    } finally {
      setLoadingMoreDocuments(false);
    }
  }, [client, documentTotal, documents.length, loadingMoreDocuments, showToast]);

  useEffect(() => {
    if (loadState.status !== "ready") return undefined;
    let controller;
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

  const clearSucceededSyncResponses = useCallback((responses) => {
    setSyncState((current) => {
      const next = { ...current };
      let changed = false;
      for (const response of responses) {
        const run = response?.syncRun;
        if (String(run?.status || "").toLowerCase() !== "succeeded") continue;
        const sourceId = response?.source?.id || run?.sourceId;
        if (!sourceId) continue;
        const currentState = current[sourceId];
        if (!currentState) continue;
        if (currentState.runId && run?.id && currentState.runId !== run.id) continue;
        delete next[sourceId];
        changed = true;
      }
      return changed ? next : current;
    });
  }, []);

  const pollSyncResponse = useCallback((response) => {
    const run = response?.syncRun;
    const sourceId = response?.source?.id || run?.sourceId;
    if (!run?.id || !sourceId || !isActiveSyncStatus(run.status)) return;

    const existingPoll = syncPollControllers.current.get(sourceId);
    if (
      existingPoll?.runId === run.id
      && !existingPoll.controller.signal.aborted
    ) return;
    if (
      existingPoll
      && !existingPoll.controller.signal.aborted
      && isDemonstrablyOlderSyncRun(run, existingPoll.runId, existingPoll.createdAt)
    ) return;
    if (existingPoll) {
      existingPoll.controller.abort();
      syncPollControllers.current.delete(sourceId);
    }
    const controller = new AbortController();
    syncPollControllers.current.set(sourceId, {
      controller,
      runId: run.id,
      createdAt: run.createdAt,
    });

    function ownsPoll() {
      const currentPoll = syncPollControllers.current.get(sourceId);
      return !controller.signal.aborted
        && currentPoll?.controller === controller
        && currentPoll.runId === run.id;
    }

    function updateRunState(update) {
      if (!ownsPoll()) return;
      setSyncState((current) => {
        if (!ownsPoll()) return current;
        const currentState = current[sourceId];
        if (currentState?.runId && currentState.runId !== run.id) return current;
        return {
          ...current,
          [sourceId]: update(currentState || {}),
        };
      });
    }

    void (async () => {
      let failures = 0;
      let pollDelayMillis = SYNC_POLL_INTERVAL_MILLIS;
      while (ownsPoll()) {
        if (!(await waitForPoll(pollDelayMillis, controller.signal))) return;
        try {
          const currentRun = await client.getSyncRun(run.id, {
            signal: controller.signal,
          });
          if (!ownsPoll()) return;
          failures = 0;
          pollDelayMillis = SYNC_POLL_INTERVAL_MILLIS;
          const status = String(currentRun.status || "unknown").toLowerCase();
          const failureStage = currentRun.failureStage;
          const failureCode = currentRun.failureCode;
          updateRunState(() => ({
            pending: false,
            runId: run.id,
            createdAt: run.createdAt || currentRun.createdAt,
            status,
            failureStage,
            failureCode,
            pollPaused: false,
            error:
              isUnsuccessfulSyncStatus(status)
                ? syncFailureMessage({ failureCode, failureStage })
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
                source: response?.source,
                syncRun: { ...currentRun, id: run.id, sourceId },
              }]);
            }
            if (isUnsuccessfulSyncStatus(status)) {
              showToast(syncFailureMessage({ failureCode, failureStage }), "error");
            }
            return;
          }
        } catch (failure) {
          if (failure?.name === "AbortError" || !ownsPoll()) return;
          failures += 1;
          pollDelayMillis = Math.min(
            SYNC_POLL_INTERVAL_MILLIS * (2 ** Math.min(failures, 4)),
            SYNC_POLL_MAX_RETRY_DELAY_MILLIS,
          );
          if (failures >= SYNC_POLL_FAILURE_NOTICE_THRESHOLD) {
            updateRunState((currentState) => ({
              ...currentState,
              pending: false,
              runId: run.id,
              status: isActiveSyncStatus(currentState.status)
                ? currentState.status
                : String(run.status).toLowerCase(),
              pollPaused: true,
              error: "Automatic status refresh is retrying; synchronization is still treated as active.",
            }));
          }
        }
      }
    })().finally(() => {
      if (syncPollControllers.current.get(sourceId)?.controller === controller) {
        syncPollControllers.current.delete(sourceId);
      }
    });
  }, [clearSucceededSyncResponses, client, refreshKnowledgeCollections, showToast]);

  const recordSyncResponses = useCallback((responses) => {
    const acceptedResponses = responses.filter((response) => {
      const run = response?.syncRun;
      const sourceId = response?.source?.id || run?.sourceId;
      if (!run?.id || !sourceId) return true;
      const activePoll = syncPollControllers.current.get(sourceId);
      const currentState = syncStateRef.current[sourceId];
      const existingRunId = activePoll?.runId || currentState?.runId;
      const existingCreatedAt = activePoll?.createdAt || currentState?.createdAt;
      return !isDemonstrablyOlderSyncRun(run, existingRunId, existingCreatedAt);
    });
    const nextSources = acceptedResponses.map((response) => response.source).filter(Boolean);
    if (nextSources.length > 0) {
      setSources((current) => mergeSourceViews(current, nextSources));
    }
    setSyncState((current) => {
      const next = { ...current };
      for (const response of acceptedResponses) {
        const sourceId = response.source?.id || response.syncRun?.sourceId;
        if (!sourceId) continue;
        const currentState = next[sourceId];
        if (isDemonstrablyOlderSyncRun(
          response.syncRun,
          currentState?.runId,
          currentState?.createdAt,
        )) continue;
        const status = String(
          response.syncRun?.status || response.source?.status || "unknown",
        ).toLowerCase();
        const failureStage = response.syncRun?.failureStage || response.source?.lastErrorStage;
        const failureCode = response.syncRun?.failureCode || response.source?.lastErrorCode;
        next[sourceId] = {
          pending: false,
          runId: response.syncRun?.id,
          createdAt: response.syncRun?.createdAt || currentState?.createdAt,
          status,
          failureStage,
          failureCode,
          pollPaused: false,
          error: isUnsuccessfulSyncStatus(status)
            ? syncFailureMessage({ failureCode, failureStage })
            : "",
        };
      }
      return next;
    });
    acceptedResponses.forEach(pollSyncResponse);
  }, [pollSyncResponse]);

  useEffect(() => {
    if (routeRevalidationEpoch === 0) return;
    const currentSources = sourcesRef.current;
    const currentSyncState = syncStateRef.current;
    const terminalSources = new Map();

    for (const source of currentSources) {
      const state = currentSyncState[source.id];
      if (!state?.runId || !isActiveSyncStatus(state.status)) continue;
      const sourceStatus = String(source.health || source.status || "unknown").toLowerCase();
      if (isSyncInProgressStatus(sourceStatus)) {
        pollSyncResponse({
          source,
          syncRun: {
            id: state.runId,
            sourceId: source.id,
            status: state.status,
            createdAt: state.createdAt,
          },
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
          if (!state || !isActiveSyncStatus(state.status)) continue;
          const failureStage = source.lastErrorStage;
          const failureCode = source.lastErrorCode;
          next[sourceId] = {
            ...state,
            pending: false,
            status: sourceStatus,
            failureStage,
            failureCode,
            pollPaused: false,
            error: sourceStatus === "degraded"
              ? syncFailureMessage({ failureCode, failureStage })
              : "",
          };
        }
        return next;
      });
    }
  }, [pollSyncResponse, routeRevalidationEpoch]);

  const selectDocument = useCallback(
    (id, view = "page") => {
      const document = documents.find((item) => item.id === id);
      if (document) {
        setRecentDocuments((recent) =>
          uniqueDocuments([document, ...recent]).slice(0, 5),
        );
      }
      setSearchOpen(false);
      setSearchQuery("");
      navigate(documentPath(id, view));
    },
    [documents, navigate],
  );

  const askQuestion = useCallback(
    (question, nextScope = scope, nextDetail = answerDetail) => {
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
    question,
    nextScope = scope,
    nextDetail = answerDetail,
  ) => {
    const normalizedQuestion = question?.trim();
    if (!normalizedQuestion || pageCreateState.status === "loading") return;
    const normalizedDetail = normalizeAnswerDetail(nextDetail);

    pageCreateController.current?.abort();
    const controller = new AbortController();
    const startingPrincipalRevision = principalRevisionRef.current;
    pageCreateController.current = controller;
    setScope(nextScope);
    setAnswerDetail(normalizedDetail);
    setPageCreateState({ status: "loading", error: "" });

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
        error: "",
        items: [page, ...current.items.filter((item) => item.id !== page.id)],
      }));
      setPageCreateState({ status: "idle", error: "" });
      navigate(pagePath(page.id), { replace: true });
    } catch (error) {
      if (error?.name !== "AbortError" && !controller.signal.aborted) {
        setPageCreateState({
          status: "error",
          error: error.message || "The page could not be created.",
        });
      }
    } finally {
      if (pageCreateController.current === controller) {
        pageCreateController.current = null;
      }
    }
  }, [answerDetail, client, navigate, pageCreateState.status, scope]);

  useEffect(() => {
    if (route.name === "page-new") return;
    pageCreateController.current?.abort();
    pageCreateController.current = null;
    setPageCreateState({ status: "idle", error: "" });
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
        setRouteState({ key: route.key, status: "loading", data: null, error: "" });
        try {
          const result = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setRouteState({ key: route.key, status: "ready", data: result, error: "" });
        } catch (error) {
          if (error?.name !== "AbortError") {
            setRouteState({ key: route.key, status: "error", data: null, error: error.message });
          }
        }
        return;
      }

      if (route.name === "project") {
        setRouteState({ key: route.key, status: "loading", data: null, error: "" });
        try {
          const result = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setRouteState({ key: route.key, status: "ready", data: result, error: "" });
        } catch (error) {
          if (error?.name !== "AbortError") {
            setRouteState({ key: route.key, status: "error", data: null, error: error.message });
          }
        }
        return;
      }

      if (route.name === "answer") {
        setRouteState({ key: route.key, status: "loading", data: null, error: "" });
        try {
          const answer = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setScope(answer.scope);
          setAnswerDetail(answer.detail);
          setRouteState({ key: route.key, status: "ready", data: answer, error: "" });
        } catch (error) {
          if (error?.name !== "AbortError") {
            setRouteState({ key: route.key, status: "error", data: null, error: error.message });
          }
        }
        return;
      }

      if (route.name === "page") {
        setRouteState({ key: route.key, status: "loading", data: null, error: "" });
        try {
          const page = await loadPermissionBearingRoute(client, route, {
            signal: controller.signal,
          });
          if (controller.signal.aborted) return;
          setScope(page.scope);
          setAnswerDetail(page.detail);
          setRouteState({ key: route.key, status: "ready", data: page, error: "" });
        } catch (error) {
          if (error?.name !== "AbortError") {
            setRouteState({ key: route.key, status: "error", data: null, error: error.message });
          }
        }
        return;
      }

      if (route.name === "ask") return;

      setRouteState({ key: route.key, status: "idle", data: null, error: "" });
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
    setRouteState({ key: route.key, status: "loading", data: null, error: "" });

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
        if (error?.name !== "AbortError") {
          setRouteState({
            key: route.key,
            status: "error",
            data: null,
            error: error.message || "The answer could not be prepared.",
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

  const openConnectDialog = useCallback((target) => {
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
    function handleGlobalKeydown(event) {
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

  function navigateSection(section) {
    const paths = {
      home: "/",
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

  async function syncSource(sourceId) {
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
      const status = String(result.syncRun?.status || "unknown").toLowerCase();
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
      if (error?.name === "AbortError" || controller.signal.aborted) return;
      const message = error.message || "Source sync could not be started.";
      setSyncState((current) => ({
        ...current,
        [sourceId]: { pending: false, error: message },
      }));
      showToast(message, "error");
    } finally {
      managementRequestControllers.current.delete(controller);
    }
  }

  async function submitSourceManagement({ intent, request, sourceId, type }) {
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

      let responses;
      if (type === "repository") {
        responses = [await client.createRepositorySource(request, { signal: controller.signal })];
      } else if (type === "slack") {
        responses = (await client.createSlackSources(request, { signal: controller.signal })).sources;
      } else if (type === "confluence") {
        responses = (await client.createConfluenceSources(request, { signal: controller.signal })).sources;
      } else if (type === "jira") {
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
        (response) => String(response.syncRun?.status).toLowerCase() === "failed",
      );
      if (failed.length > 0) {
        const names = failed.map((response) => response.source?.name).filter(Boolean);
        throw new Error(
          names.length > 0
            ? `Connected ${names.join(", ")}, but initial synchronization failed.`
            : "The source was connected, but initial synchronization failed.",
        );
      }
      const activeStatuses = responses
        .map((response) => String(response.syncRun?.status || "").toLowerCase())
        .filter(isActiveSyncStatus);
      const sourceLabel = responses.length === 1 ? "Source" : `${responses.length} sources`;
      let message = `${sourceLabel} connected; evidence refresh is temporarily unavailable`;
      if (activeStatuses.length > 0) {
        message = `${sourceLabel} connected; synchronization ${activeStatuses[0]}`;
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

  if (loadState.status === "error" || !bootstrap) {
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

  const routeDataCurrent = routeState.key === route.key ? routeState : {
    key: route.key,
    status: "loading",
    data: null,
    error: "",
  };
  const sourcesNeedReview = sources.some(
    (source) => source.health !== "healthy",
  );

  let content;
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
        pagesError={pagesState.error}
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
        error={pagesState.error}
        onCreatePage={() => navigate("/pages/new")}
        onOpenPage={(id) => navigate(pagePath(id))}
        onRetry={() => void loadPages()}
        pages={pagesState.items}
        status={pagesState.status}
      />
    );
  } else if (route.name === "page-new") {
    content = (
      <CreatePagePage
        answerDetail={answerDetail}
        disabled={runtimeMode === "local-fallback"}
        error={pageCreateState.error}
        onCreate={createPage}
        onAnswerDetailChange={setAnswerDetail}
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
        kind={route.kind}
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
    } else {
      const { document, related = [] } = routeDataCurrent.data;
      const documentScope = { type: "document", id: document.id, label: document.title };
      const documentScopes = [documentScope, ...scopes];
      content = route.view === "agent" ? (
        <AgentView
          canonicalPath={documentPath(document.id)}
          subject={document}
          json={serializeAgentJson({ document, related })}
          markdown={serializeDocumentMarkdown(document, related)}
          onCopied={showToast}
          onOpenSourceLocator={() =>
            document.sourceLocator &&
            setSourceTarget({
              intent: "source",
              locator: document.sourceLocator,
              title: document.title,
            })
          }
          onOpenSource={() => navigate("/sources")}
          onShowPage={() => navigate(documentPath(document.id))}
          sourceLocator={document.sourceLocator}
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
          source={sources.find((source) => source.id === document.sourceId)}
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
    } else {
      const answer = routeDataCurrent.data;
      const answerScopes = [
        answer.scope,
        ...scopes.filter((item) => scopeKey(item) !== scopeKey(answer.scope)),
      ];
      content = route.view === "agent" ? (
        <AgentView
          canonicalPath={answerPath(answer.id)}
          subject={{ ...answer, kind: "answer", title: answer.question }}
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
          onFeedback={(rating) => client.sendFeedback(answer.id, { rating })}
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
        error={retrievalSearch.error}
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
      <ConnectSourceDialog
        intent={connectTarget?.intent}
        isOpen={Boolean(connectTarget)}
        onClose={closeConnectDialog}
        onSubmit={submitSourceManagement}
        projects={projects}
        source={connectTarget?.source}
      />
      <SourceLocatorDialog
        intent={sourceTarget?.intent}
        isOpen={Boolean(sourceTarget)}
        locator={sourceTarget?.locator}
        onClose={() => setSourceTarget(null)}
        onCopied={showToast}
        title={sourceTarget?.title}
      />
      <Toast message={toast.message} tone={toast.tone} />
    </div>
  );
}

function searchFiltersForScope(scope) {
  if (scope?.type === "project" && scope.id) return { projectIds: [scope.id] };
  if (scope?.type === "source" && scope.id) return { sourceIds: [scope.id] };
  return {};
}

function runtimeSearchUnavailable(bootstrap, client) {
  return bootstrap?.runtime?.mode === "local-fallback" || client.mode === "local-fallback";
}
