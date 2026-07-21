import {
  Article,
  ArrowsClockwise,
  CheckCircle,
  GithubLogo,
  Kanban,
  LockKey,
  PlugsConnected,
  SlackLogo,
  WarningCircle,
} from "@phosphor-icons/react";
import type { Icon } from "@phosphor-icons/react";
import type {
  KnowledgeSource,
  RuntimeMode,
  SourceKind,
  SourceStatus,
  SyncRunStatus,
} from "../contracts";
import {
  formatKnowledgeDateTime,
  isSyncInProgressStatus,
  syncFailureMessage,
  titleCase,
} from "../knowledge-utils";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import { Markdown } from "./Markdown";

const SOURCE_ICONS: Partial<Record<SourceKind, Icon>> = {
  repository: GithubLogo,
  slack: SlackLogo,
  confluence: Article,
  jira: Kanban,
};

export interface SourceSyncUiState {
  createdAt?: string;
  error?: string;
  failureCode?: string;
  failureStage?: string;
  pending?: boolean;
  pollPaused?: boolean;
  runId?: string;
  status?: SourceDisplayStatus;
}

type SourceDisplayStatus = SourceStatus | SyncRunStatus;

function isUnsuccessfulStatus(status: SourceDisplayStatus | undefined): boolean {
  return status === "failed" || status === "cancelled";
}

function syncFailureDetails(
  failureCode: string | undefined,
  failureStage: string | undefined,
): { failureCode?: string; failureStage?: string } {
  return {
    ...(failureCode ? { failureCode } : {}),
    ...(failureStage ? { failureStage } : {}),
  };
}

export interface SourcesPageProps {
  canManageSources?: boolean;
  onAskSource?: (source: KnowledgeSource) => void;
  onConnect?: () => void;
  onManageAccess?: (source: KnowledgeSource) => void;
  onSync?: (sourceId: string) => void;
  runtimeMode?: RuntimeMode;
  sources: readonly KnowledgeSource[];
  syncState?: Readonly<Record<string, SourceSyncUiState | undefined>>;
}

function isHealthy(status: SourceDisplayStatus): boolean {
  return status === "healthy";
}

function sourceDisplayStatus(
  source: KnowledgeSource,
  state: SourceSyncUiState = {},
): SourceDisplayStatus {
  if (state.pending) return "syncing";
  if (state.status && state.status !== "succeeded") return state.status;
  return source.health || source.status || state.status || "unknown";
}

export function SourcesPage({
  canManageSources = false,
  onAskSource = () => {},
  onConnect = () => {},
  onManageAccess = () => {},
  onSync = () => {},
  runtimeMode = "live",
  sources,
  syncState = {},
}: SourcesPageProps) {
  const healthyCount = sources.filter((source) =>
    isHealthy(sourceDisplayStatus(source, syncState[source.id])),
  ).length;
  const documentCount = sources.reduce(
    (sum, source) => sum + (Number(source.documentCount) || 0),
    0,
  );
  const lastSyncAt = sources
    .map((source) => source.lastSyncAt)
    .filter((value): value is string => Boolean(value))
    .sort()
    .at(-1);
  const liveSync = runtimeMode === "live";

  return (
    <main className="sources-page">
      <header className="catalog-header sources-header">
        <span className="catalog-icon"><PlugsConnected size={27} weight="duotone" /></span>
        <div>
          <h1>Knowledge sources</h1>
          <p>Connect approved sources, review read access, and keep indexed knowledge current.</p>
        </div>
        {canManageSources ? (
          <button className="primary-button" onClick={onConnect} type="button">
            <PlugsConnected aria-hidden="true" size={18} />
            Connect source
          </button>
        ) : null}
      </header>

      {sources.length > 0 ? (
        <div className={`source-truth-note ${healthyCount < sources.length ? "needs-review" : ""}`}>
          {healthyCount < sources.length ? (
            <WarningCircle aria-hidden="true" size={20} />
          ) : (
            <CheckCircle aria-hidden="true" size={20} weight="fill" />
          )}
          <div>
            <strong>
              {healthyCount === sources.length
                ? `All ${sources.length} sources are healthy`
                : `${healthyCount} of ${sources.length} sources are healthy`}
            </strong>
            <span>
              {documentCount} indexed documents · Last activity {formatKnowledgeDateTime(lastSyncAt)}. Each person only searches sources they can read.
            </span>
          </div>
        </div>
      ) : null}

      {sources.length > 0 ? (
        <section className="retrieval-source-list" aria-label="Connected knowledge sources">
          {sources.map((source) => {
            const Icon = SOURCE_ICONS[source.kind] ?? Article;
            const state = syncState[source.id] || {};
            const displayStatus = sourceDisplayStatus(source, state);
            const healthy = isHealthy(displayStatus);
            const syncInProgress = state.pending || isSyncInProgressStatus(displayStatus);
            const failureMessage = state.error || (
              isUnsuccessfulStatus(state.status) || source.lastError || displayStatus === "degraded"
                ? syncFailureMessage(syncFailureDetails(
                    state.failureCode || source.lastErrorCode,
                    state.failureStage || source.lastErrorStage,
                  ))
                : ""
            );
            return (
              <article className="retrieval-source-card" key={source.id}>
                <span className={`source-logo ${source.kind}`}><Icon aria-hidden="true" size={23} /></span>
                <div className="retrieval-source-copy">
                  <div>
                    <h2>{source.name}</h2>
                    <span className={`source-state ${healthy ? "healthy" : "review"}`}>
                      {healthy ? <CheckCircle size={16} weight="fill" /> : <WarningCircle size={16} />}
                      {titleCase(displayStatus)}
                    </span>
                  </div>
                  <Markdown allowLinks={false} as="p" inline>{source.description}</Markdown>
                  <dl>
                    <div>
                      <dt><LockKey size={14} /> Permission</dt>
                      <dd>{source.permission || "Inherited workspace access"}</dd>
                    </div>
                    <div>
                      <dt>Coverage</dt>
                      <dd>{Number(source.documentCount) || 0} documents</dd>
                    </div>
                    <div>
                      <dt>Authority</dt>
                      <dd><KnowledgeStateBadge value={source} /></dd>
                    </div>
                    <div>
                      <dt>Last sync</dt>
                      <dd>{formatKnowledgeDateTime(source.lastSyncAt)}</dd>
                    </div>
                  </dl>
                  {failureMessage ? (
                    <div className="source-error"><WarningCircle size={16} /> {failureMessage}</div>
                  ) : null}
                </div>
                <div className="source-actions">
                  <button
                    className="secondary-button"
                    onClick={() => onAskSource(source)}
                    type="button"
                  >
                    Ask source
                  </button>
                  {canManageSources ? (
                    <>
                      <button
                        className="secondary-button"
                        onClick={() => onManageAccess(source)}
                        type="button"
                      >
                        <LockKey aria-hidden="true" size={16} />
                        Set read access
                      </button>
                      <button
                        className="secondary-button"
                        disabled={!liveSync || syncInProgress}
                        onClick={() => onSync(source.id)}
                        title={
                          !liveSync
                            ? "Sync requires the retrieval API"
                            : syncInProgress
                              ? "Source synchronization is already active"
                              : "Start source synchronization"
                        }
                        type="button"
                      >
                        <ArrowsClockwise className={syncInProgress ? "is-spinning" : ""} size={17} />
                        {displayStatus === "queued" ? "Queued" : syncInProgress ? "Syncing…" : "Sync now"}
                      </button>
                    </>
                  ) : null}
                </div>
              </article>
            );
          })}
        </section>
      ) : (
        <section className="project-empty">
          <PlugsConnected aria-hidden="true" size={28} />
          <div>
            <h2>No sources connected</h2>
            <p>Connect an authorized source through the backend before asking questions or browsing evidence.</p>
          </div>
        </section>
      )}

      {!liveSync ? (
        <aside className="local-mode-note">
          <WarningCircle aria-hidden="true" size={18} />
          <div>
            <strong>Local fallback is read-only</strong>
            <span>Restore the retrieval API to run source synchronization and refresh source health.</span>
          </div>
        </aside>
      ) : null}
    </main>
  );
}
