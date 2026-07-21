import {
  Article,
  FolderOpen,
  Kanban,
  LockKey,
  PlugsConnected,
  SlackLogo,
  WarningCircle,
  X,
} from "@phosphor-icons/react";
import { useEffect, useRef, useState } from "react";
import { trapDialogTab } from "../dialog-focus.js";
import {
  buildSourceAccessRequest,
  buildSourceConnectionRequest,
  EMPTY_SOURCE_FORM,
} from "../source-connection.js";

const SOURCE_TYPES = [
  { id: "repository", label: "Local repository", icon: FolderOpen },
  { id: "slack", label: "Slack", icon: SlackLogo },
  { id: "confluence", label: "Confluence", icon: Article },
  { id: "jira", label: "Jira", icon: Kanban },
];

const ACCESS_FIELDS = [
  {
    key: "accessUsers",
    label: "Users",
    hint: "User principal IDs, separated by commas or new lines.",
  },
  {
    key: "accessGroups",
    label: "Groups",
    hint: "Group principal IDs, separated by commas or new lines.",
  },
  {
    key: "accessRoles",
    label: "Roles",
    hint: "Role principal IDs, separated by commas or new lines.",
  },
  {
    key: "accessServices",
    label: "Services",
    hint: "Service principal IDs, separated by commas or new lines.",
  },
];

function freshValues() {
  return { ...EMPTY_SOURCE_FORM, projectIds: [] };
}

export function ConnectSourceDialog({
  initialType = "repository",
  intent = "connect",
  isOpen,
  onClose = () => {},
  onSubmit = async () => {},
  projects = [],
  source,
}) {
  const dialogRef = useRef(null);
  const initialFocusRef = useRef(null);
  const previousFocusRef = useRef(null);
  const [type, setType] = useState(initialType);
  const [values, setValues] = useState(freshValues);
  const [error, setError] = useState("");
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (!isOpen) return undefined;
    previousFocusRef.current = document.activeElement;
    setType(SOURCE_TYPES.some((item) => item.id === initialType) ? initialType : "repository");
    setValues(freshValues());
    setError("");
    setSubmitting(false);
    initialFocusRef.current?.focus();
    return () => {
      const previous = previousFocusRef.current;
      if (previous?.isConnected && typeof previous.focus === "function") {
        previous.focus();
      }
    };
  }, [initialType, intent, isOpen, source?.id]);

  if (!isOpen) return null;

  const editingAccess = intent === "access";
  const selectedType = SOURCE_TYPES.find((item) => item.id === type) || SOURCE_TYPES[0];
  const HeaderIcon = editingAccess ? LockKey : selectedType.icon;

  function updateValue(event) {
    const { name, value } = event.target;
    setValues((current) => ({ ...current, [name]: value }));
  }

  function toggleProject(projectId) {
    setValues((current) => ({
      ...current,
      projectIds: current.projectIds.includes(projectId)
        ? current.projectIds.filter((id) => id !== projectId)
        : [...current.projectIds, projectId],
    }));
  }

  function handleDialogKeyDown(event) {
    if (event.key === "Escape") {
      event.preventDefault();
      event.stopPropagation();
      onClose();
      return;
    }
    trapDialogTab(event, dialogRef.current);
  }

  async function handleSubmit(event) {
    event.preventDefault();
    if (submitting) return;
    setError("");
    setSubmitting(true);
    try {
      const request = editingAccess
        ? buildSourceAccessRequest(values)
        : buildSourceConnectionRequest(type, values);
      await onSubmit({
        intent: editingAccess ? "access" : "connect",
        request,
        sourceId: source?.id,
        type,
      });
      onClose();
    } catch (failure) {
      setError(failure?.message || "The source could not be connected.");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <div className="dialog-layer connect-source-layer" role="presentation">
      <button
        aria-label={editingAccess ? "Close source access dialog" : "Close source connection dialog"}
        className="dialog-backdrop"
        onClick={onClose}
        type="button"
      />
      <section
        aria-describedby={`connect-source-description${error ? " connect-source-error" : ""}`}
        aria-labelledby="connect-source-title"
        aria-modal="true"
        className="connect-source-dialog"
        onKeyDown={handleDialogKeyDown}
        ref={dialogRef}
        role="dialog"
      >
        <header>
          <span className="connect-source-symbol">
            <HeaderIcon aria-hidden="true" size={22} weight="duotone" />
          </span>
          <div>
            <span>{editingAccess ? "Permission boundary" : selectedType.label}</span>
            <h2 id="connect-source-title">
              {editingAccess ? `Set read access for ${source?.name || "source"}` : "Connect a knowledge source"}
            </h2>
          </div>
          <button
            aria-label={editingAccess ? "Close source access dialog" : "Close source connection dialog"}
            className="icon-button"
            onClick={onClose}
            type="button"
          >
            <X aria-hidden="true" size={19} />
          </button>
        </header>

        <form aria-busy={submitting} onSubmit={handleSubmit}>
          <div className="connect-source-body">
            <p id="connect-source-description">
              {editingAccess
                ? "Replace the explicit read mappings for this source. Installer, administrator, manager, and deny rules remain controlled by the backend."
                : "Connect an approved system of record. The source stays authoritative; this workspace stores permission-filtered evidence and synchronization state."}
            </p>

            {!editingAccess ? (
              <label className="source-form-field source-type-field">
                <span>Source type</span>
                <select
                  name="sourceType"
                  onChange={(event) => {
                    setType(event.target.value);
                    setError("");
                  }}
                  ref={initialFocusRef}
                  value={type}
                >
                  {SOURCE_TYPES.map((item) => (
                    <option key={item.id} value={item.id}>{item.label}</option>
                  ))}
                </select>
              </label>
            ) : null}

            {!editingAccess && type === "repository" ? (
              <div className="source-form-grid">
                <label className="source-form-field">
                  <span>Source name</span>
                  <input
                    autoComplete="off"
                    maxLength={200}
                    name="name"
                    onChange={updateValue}
                    placeholder="Product repository"
                    required
                    value={values.name}
                  />
                </label>
                <label className="source-form-field source-form-field-wide">
                  <span>Absolute path on the backend host</span>
                  <input
                    autoCapitalize="none"
                    autoComplete="off"
                    className="mono-input"
                    name="root"
                    onChange={updateValue}
                    placeholder="/Users/you/Dev/product"
                    required
                    spellCheck={false}
                    value={values.root}
                  />
                  <small>
                    Clone the repository first, then enter its full local path on the machine running Knowledge Base. URLs, file:// paths, and ~ are not expanded. The path must be inside KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS.
                  </small>
                </label>
                <label className="source-form-field">
                  <span>Code allow globs <em>Optional</em></span>
                  <textarea
                    className="mono-input"
                    name="codeAllowGlobs"
                    onChange={updateValue}
                    placeholder={"**/*.kt\n**/*.css"}
                    rows={3}
                    spellCheck={false}
                    value={values.codeAllowGlobs}
                  />
                  <small>Optional patterns for CocoIndex code discovery only. Markdown is always handled by the Kotlin prose path.</small>
                </label>
                <label className="source-form-field">
                  <span>Code deny globs <em>Optional</em></span>
                  <textarea
                    className="mono-input"
                    name="codeDenyGlobs"
                    onChange={updateValue}
                    placeholder={"**/build/**\n**/node_modules/**"}
                    rows={3}
                    spellCheck={false}
                    value={values.codeDenyGlobs}
                  />
                  <small>Optional patterns for CocoIndex code discovery only. Markdown is always handled by the Kotlin prose path.</small>
                </label>
              </div>
            ) : null}

            {!editingAccess && type === "slack" ? (
              <div className="source-form-grid">
                <label className="source-form-field">
                  <span>Workspace ID</span>
                  <input
                    autoCapitalize="none"
                    autoComplete="off"
                    className="mono-input"
                    maxLength={128}
                    name="workspaceId"
                    onChange={updateValue}
                    placeholder="W123456"
                    required
                    spellCheck={false}
                    value={values.workspaceId}
                  />
                </label>
                <label className="source-form-field">
                  <span>Workspace name</span>
                  <input
                    autoComplete="organization"
                    maxLength={200}
                    name="workspaceName"
                    onChange={updateValue}
                    placeholder="Acme"
                    required
                    value={values.workspaceName}
                  />
                </label>
                <label className="source-form-field source-form-field-wide">
                  <span>Channel ID allowlist</span>
                  <textarea
                    className="mono-input"
                    name="channelIds"
                    onChange={updateValue}
                    placeholder={"C012345\nC067890"}
                    required
                    rows={3}
                    spellCheck={false}
                    value={values.channelIds}
                  />
                  <small>One to 100 channel IDs, separated by commas or new lines.</small>
                </label>
                <label className="source-form-field">
                  <span>Bot token secret reference</span>
                  <input
                    autoCapitalize="characters"
                    autoComplete="off"
                    className="mono-input"
                    maxLength={128}
                    name="tokenSecretReference"
                    onChange={updateValue}
                    pattern="[A-Z][A-Z0-9_]*"
                    placeholder="SLACK_BOT_TOKEN"
                    required
                    spellCheck={false}
                    value={values.tokenSecretReference}
                  />
                  <small>Environment variable name only. Never enter the token value.</small>
                </label>
                <label className="source-form-field">
                  <span>Workspace URL <em>Optional</em></span>
                  <input
                    autoCapitalize="none"
                    autoComplete="url"
                    name="workspaceBaseUrl"
                    onChange={updateValue}
                    placeholder="https://acme.slack.com"
                    type="url"
                    value={values.workspaceBaseUrl}
                  />
                </label>
              </div>
            ) : null}

            {!editingAccess && (type === "confluence" || type === "jira") ? (
              <div className="source-form-grid">
                <label className="source-form-field">
                  <span>Site ID</span>
                  <input
                    autoCapitalize="none"
                    autoComplete="off"
                    className="mono-input"
                    maxLength={128}
                    name="siteId"
                    onChange={updateValue}
                    placeholder="acme"
                    required
                    spellCheck={false}
                    value={values.siteId}
                  />
                </label>
                <label className="source-form-field">
                  <span>Site name</span>
                  <input
                    autoComplete="organization"
                    maxLength={200}
                    name="siteName"
                    onChange={updateValue}
                    placeholder="Acme"
                    required
                    value={values.siteName}
                  />
                </label>
                <label className="source-form-field source-form-field-wide">
                  <span>{type === "jira" ? "Jira base URL" : "Confluence base URL"}</span>
                  <input
                    autoCapitalize="none"
                    autoComplete="url"
                    name="baseUrl"
                    onChange={updateValue}
                    placeholder="https://acme.atlassian.net"
                    required
                    type="url"
                    value={values.baseUrl}
                  />
                </label>
                <label className="source-form-field source-form-field-wide">
                  <span>
                    {type === "jira" ? "Jira project key allowlist" : "Space key allowlist"}
                  </span>
                  <textarea
                    className="mono-input"
                    name={type === "jira" ? "jiraProjectKeys" : "spaceKeys"}
                    onChange={updateValue}
                    placeholder={type === "jira" ? "ENG\nOPS" : "ENG\nRUNBOOKS"}
                    required
                    rows={3}
                    spellCheck={false}
                    value={type === "jira" ? values.jiraProjectKeys : values.spaceKeys}
                  />
                  <small>
                    {type === "jira"
                      ? "One to 100 Jira project keys, separated by commas or new lines."
                      : "One to 100 space keys, separated by commas or new lines."}
                  </small>
                </label>
                <label className="source-form-field">
                  <span>Username secret reference</span>
                  <input
                    autoCapitalize="characters"
                    autoComplete="off"
                    className="mono-input"
                    maxLength={128}
                    name="usernameSecretReference"
                    onChange={updateValue}
                    pattern="[A-Z][A-Z0-9_]*"
                    placeholder="ATLASSIAN_EMAIL"
                    required
                    spellCheck={false}
                    value={values.usernameSecretReference}
                  />
                  <small>Environment variable name only, not the Atlassian email itself.</small>
                </label>
                <label className="source-form-field">
                  <span>API token secret reference</span>
                  <input
                    autoCapitalize="characters"
                    autoComplete="off"
                    className="mono-input"
                    maxLength={128}
                    name="apiTokenSecretReference"
                    onChange={updateValue}
                    pattern="[A-Z][A-Z0-9_]*"
                    placeholder="ATLASSIAN_API_TOKEN"
                    required
                    spellCheck={false}
                    value={values.apiTokenSecretReference}
                  />
                  <small>Environment variable name only. Never enter the token value.</small>
                </label>
              </div>
            ) : null}

            {!editingAccess ? (
              <fieldset className="source-project-fieldset">
                <legend>Knowledge projects <em>Optional</em></legend>
                {projects.length > 0 ? (
                  <div className="source-project-options">
                    {projects.map((project) => (
                      <label key={project.id}>
                        <input
                          checked={values.projectIds.includes(project.id)}
                          onChange={() => toggleProject(project.id)}
                          type="checkbox"
                        />
                        <span>
                          <strong>{project.name}</strong>
                          <small>{project.summary}</small>
                        </span>
                      </label>
                    ))}
                  </div>
                ) : (
                  <p>No accessible projects are available. The source will remain workspace-scoped.</p>
                )}
              </fieldset>
            ) : null}

            <fieldset className="source-access-fieldset">
              <legend>Explicit read access</legend>
              <p>
                {editingAccess
                  ? "The API does not expose existing principal IDs. Submitting replaces explicit reader mappings with the complete set below."
                  : "Leave all mappings empty to keep the source readable only by its installer. Administrators retain management access but do not receive evidence read access."}
              </p>
              <div className="source-form-grid">
                {ACCESS_FIELDS.map((field, index) => (
                  <label className="source-form-field" key={field.key}>
                    <span>{field.label}</span>
                    <textarea
                      className="mono-input"
                      name={field.key}
                      onChange={updateValue}
                      placeholder={field.label === "Users" ? "user-123" : undefined}
                      ref={editingAccess && index === 0 ? initialFocusRef : undefined}
                      rows={2}
                      spellCheck={false}
                      value={values[field.key]}
                    />
                    <small>{field.hint}</small>
                  </label>
                ))}
              </div>
            </fieldset>

            {!editingAccess ? (
              <div className="source-secret-note">
                <LockKey aria-hidden="true" size={17} />
                <span>
                  Secret fields accept approved environment variable names only. Credential values never enter this form or source configuration.
                </span>
              </div>
            ) : null}

            {error ? (
              <div className="connect-source-error" id="connect-source-error" role="alert">
                <WarningCircle aria-hidden="true" size={17} />
                <span>{error}</span>
              </div>
            ) : null}
          </div>

          <footer>
            <span>
              {editingAccess
                ? "Access is enforced again during retrieval and citation delivery."
                : "Creation starts an immediate synchronization and reports its real status."}
            </span>
            <div>
              <button className="secondary-button" onClick={onClose} type="button">
                Cancel
              </button>
              <button className="primary-button" disabled={submitting} type="submit">
                <PlugsConnected aria-hidden="true" size={17} />
                {submitting
                  ? editingAccess ? "Saving…" : "Connecting…"
                  : editingAccess ? "Replace read access" : "Connect source"}
              </button>
            </div>
          </footer>
        </form>
      </section>
    </div>
  );
}
