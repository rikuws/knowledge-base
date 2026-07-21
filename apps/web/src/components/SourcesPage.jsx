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
import {
  formatKnowledgeDateTime,
  isSyncInProgressStatus,
  isUnsuccessfulSyncStatus,
  syncFailureMessage,
  titleCase,
} from "../knowledge-utils.js";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge.jsx";
import { Markdown } from "./Markdown.jsx";

const SOURCE_ICONS = {
  repository: GithubLogo,
  slack: SlackLogo,
  confluence: Article,
  jira: Kanban,
};

function isHealthy(source) {
  return (source.health || source.status) === "healthy";
}

function sourceDisplayStatus(source, state = {}) {
  if (state.pending) return "syncing";
  if (state.status && state.status !== "succeeded") return state.status;
  return source.health || source.status || state.status;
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
}) {
  const healthyCount = sources.filter((source) =>
    isHealthy({ ...source, health: sourceDisplayStatus(source, syncState[source.id]) }),
  ).length;
  const documentCount = sources.reduce(
    (sum, source) => sum + (Number(source.documentCount) || 0),
    0,
  );
  const lastSyncAt = sources
    .map((source) => source.lastSyncAt)
    .filter(Boolean)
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
            const healthy = isHealthy({ ...source, health: displayStatus });
            const syncInProgress = state.pending || isSyncInProgressStatus(displayStatus);
            const failureMessage = state.error || (
              isUnsuccessfulSyncStatus(state.status) || source.lastError || displayStatus === "degraded"
                ? syncFailureMessage({
                    failureCode: state.failureCode || source.lastErrorCode,
                    failureStage: state.failureStage || source.lastErrorStage,
                  })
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
