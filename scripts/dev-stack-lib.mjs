const ENVIRONMENT_KEY = /^[A-Za-z_][A-Za-z0-9_]*$/;
const CONNECTOR_SECRET_REFERENCE = /^[A-Z][A-Z0-9_]{0,127}$/;
const STARTUP_DEADLINE_ERROR =
  "Development stack did not become ready before the startup deadline";

const BASE_CHILD_ENVIRONMENT_KEYS = new Set([
  "PATH",
  "Path",
  "HOME",
  "USERPROFILE",
  "SystemRoot",
  "ComSpec",
  "PATHEXT",
  "APPDATA",
  "LOCALAPPDATA",
  "TMPDIR",
  "TMP",
  "TEMP",
  "LANG",
  "LC_ALL",
  "LC_CTYPE",
  "TZ",
  "TERM",
  "COLORTERM",
  "NO_COLOR",
  "FORCE_COLOR",
  "CI",
  "XDG_CONFIG_HOME",
  "XDG_CACHE_HOME",
  "XDG_DATA_HOME",
  "XDG_STATE_HOME",
]);

const NETWORK_ENVIRONMENT_KEYS = new Set([
  "HTTP_PROXY",
  "HTTPS_PROXY",
  "ALL_PROXY",
  "NO_PROXY",
  "http_proxy",
  "https_proxy",
  "all_proxy",
  "no_proxy",
  "SSL_CERT_FILE",
  "SSL_CERT_DIR",
  "NODE_EXTRA_CA_CERTS",
]);

const DOCKER_ENVIRONMENT_KEYS = new Set([
  ...NETWORK_ENVIRONMENT_KEYS,
  "SSH_AUTH_SOCK",
  "COMPOSE_PROJECT_NAME",
  "COMPOSE_FILE",
  "COMPOSE_PROFILES",
  "COMPOSE_PARALLEL_LIMIT",
  "COMPOSE_PROGRESS",
  "COMPOSE_ANSI",
  "COMPOSE_STATUS_STDOUT",
  "COMPOSE_IGNORE_ORPHANS",
  "COMPOSE_REMOVE_ORPHANS",
  "COMPOSE_MENU",
  "COMPOSE_EXPERIMENTAL",
  "COMPOSE_BAKE",
]);

const COCOINDEX_WORKER_ENVIRONMENT_KEYS = new Set([
  "POSTGRES_URL",
  "GRANITE_EMBED_MODEL",
  "GRANITE_EMBED_REVISION",
  "GRANITE_EMBED_DEVICE",
  "GRANITE_EMBED_BATCH_SIZE",
  "COCOINDEX_DISABLE_USAGE_TRACKING",
  "COCOINDEX_DB",
  "COCOINDEX_LMDB_MAX_DBS",
  "COCOINDEX_LMDB_MAP_SIZE",
  "DO_NOT_TRACK",
  "HF_HOME",
  "HF_HUB_CACHE",
  "HF_HUB_DISABLE_TELEMETRY",
  "HF_HUB_OFFLINE",
  "HF_TOKEN",
  "HUGGING_FACE_HUB_TOKEN",
  "TRANSFORMERS_CACHE",
  "TRANSFORMERS_OFFLINE",
  "SENTENCE_TRANSFORMERS_HOME",
  "TORCH_HOME",
  "REQUESTS_CA_BUNDLE",
]);

const COCOINDEX_ENVIRONMENT_KEYS = new Set([
  ...NETWORK_ENVIRONMENT_KEYS,
  ...COCOINDEX_WORKER_ENVIRONMENT_KEYS,
  "KNOWLEDGE_INDEXER_DATABASE_URL",
  "KNOWLEDGE_COCOINDEX_TOKEN",
  "TOKENIZERS_PARALLELISM",
  "CURL_CA_BUNDLE",
]);

const KTOR_RUNTIME_ENVIRONMENT_KEYS = new Set([
  ...NETWORK_ENVIRONMENT_KEYS,
  "JAVA_HOME",
  "JDK_HOME",
  "GRADLE_USER_HOME",
  "JAVA_OPTS",
  "GRADLE_OPTS",
  "JAVA_TOOL_OPTIONS",
  "COPILOT_HOME",
  "COPILOT_GH_HOST",
  "GH_HOST",
]);

const COPILOT_CHILD_ENVIRONMENT_KEYS = new Set([
  "COPILOT_HOME",
  "COPILOT_GH_HOST",
  "GH_HOST",
]);

const KTOR_APPLICATION_ENVIRONMENT_KEYS = new Set([
  "KNOWLEDGE_STORAGE",
  "KNOWLEDGE_BIND_HOST",
  "KNOWLEDGE_REQUIRE_PRINCIPAL",
  "KNOWLEDGE_SYNC_CONCURRENCY",
  "KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS",
  "KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS",
  "KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS",
  "KNOWLEDGE_INDEXER_DIRECTORY",
  "KNOWLEDGE_COCOINDEX_COMMAND",
  "KNOWLEDGE_COCOINDEX_URL",
  "KNOWLEDGE_COCOINDEX_TOKEN",
  "KNOWLEDGE_AI_BASE_URL",
  "KNOWLEDGE_AI_API_KEY",
  "KNOWLEDGE_CHAT_MODEL",
  "KNOWLEDGE_EMBEDDING_BASE_URL",
  "KNOWLEDGE_EMBEDDING_API_KEY",
  "KNOWLEDGE_EMBEDDING_MODEL",
  "KNOWLEDGE_EMBEDDING_REVISION",
  "KNOWLEDGE_EMBEDDING_DIMENSIONS",
  "KNOWLEDGE_EMBEDDING_GENERATION",
  "KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT",
  "KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT",
  "KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS",
  "KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS",
  "KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS",
  "KNOWLEDGE_COPILOT_CLI_ENABLED",
  "KNOWLEDGE_COPILOT_COMMAND",
  "KNOWLEDGE_COPILOT_MODEL",
  "KNOWLEDGE_COPILOT_REASONING_EFFORT",
  "KNOWLEDGE_COPILOT_TIMEOUT_SECONDS",
  "KNOWLEDGE_WEB_DIST",
  "KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES",
  "KNOWLEDGE_ALLOWED_SLACK_API_HOSTS",
  "KNOWLEDGE_ALLOWED_SLACK_WORKSPACE_HOSTS",
  "KNOWLEDGE_ALLOWED_CONFLUENCE_HOSTS",
  "KNOWLEDGE_ALLOWED_JIRA_HOSTS",
]);

const VITE_ENVIRONMENT_KEYS = new Set([
  "NODE_OPTIONS",
  "NODE_EXTRA_CA_CERTS",
  "BROWSER",
  "KNOWLEDGE_BIND_HOST",
  "KNOWLEDGE_API_PROXY_TARGET",
]);

export function abortableDelay(milliseconds, signal) {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(signal.reason);
      return;
    }

    const onAbort = () => {
      clearTimeout(timer);
      signal.removeEventListener("abort", onAbort);
      reject(signal.reason);
    };
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, milliseconds);
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

function syntaxError(lineNumber) {
  return new Error(`Invalid .env syntax at line ${lineNumber}`);
}

function parseQuotedValue(rawValue, quote, lineNumber) {
  let value = "";

  for (let index = 1; index < rawValue.length; index += 1) {
    const character = rawValue[index];
    if (character === quote) {
      const suffix = rawValue.slice(index + 1).trim();
      if (suffix !== "" && !suffix.startsWith("#")) {
        throw syntaxError(lineNumber);
      }
      return value;
    }

    if (quote === '"' && character === "\\") {
      index += 1;
      if (index >= rawValue.length) {
        throw syntaxError(lineNumber);
      }
      const escaped = rawValue[index];
      const replacements = {
        "\\": "\\",
        '"': '"',
        n: "\n",
        r: "\r",
        t: "\t",
      };
      value += Object.hasOwn(replacements, escaped)
        ? replacements[escaped]
        : `\\${escaped}`;
      continue;
    }

    value += character;
  }

  throw syntaxError(lineNumber);
}

function parseValue(rawValue, lineNumber) {
  const trimmed = rawValue.trim();
  if (trimmed === "") return "";
  if (trimmed.startsWith("'") || trimmed.startsWith('"')) {
    return parseQuotedValue(trimmed, trimmed[0], lineNumber);
  }
  return trimmed.split("#", 1)[0].trimEnd();
}

/**
 * Parse the deliberately small, portable subset of dotenv used by this project.
 * Values are data only: command substitution, interpolation, and shell expansion
 * are never performed.
 */
export function parseDotEnv(contents) {
  const parsed = Object.create(null);
  const lines = contents.replace(/^\uFEFF/, "").split("\n");

  lines.forEach((lineWithPossibleCarriageReturn, index) => {
    const lineNumber = index + 1;
    const line = lineWithPossibleCarriageReturn.replace(/\r$/, "");
    const trimmed = line.trim();
    if (trimmed === "" || trimmed.startsWith("#")) return;

    const assignment = line.match(
      /^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$/,
    );
    if (!assignment || !ENVIRONMENT_KEY.test(assignment[1])) {
      throw syntaxError(lineNumber);
    }

    const value = parseValue(assignment[2], lineNumber);
    if (value.includes("\0")) throw syntaxError(lineNumber);
    parsed[assignment[1]] = value;
  });

  return parsed;
}

/** Existing exported values, including explicitly empty ones, take precedence. */
export function mergeEnvironment(exportedEnvironment, fileEnvironment) {
  return Object.assign(
    Object.create(null),
    fileEnvironment,
    exportedEnvironment,
  );
}

function selectEnvironment(environment, keys, prefixes = []) {
  const selected = Object.create(null);
  for (const [name, value] of Object.entries(environment)) {
    if (
      typeof value === "string" &&
      (BASE_CHILD_ENVIRONMENT_KEYS.has(name) ||
        keys.has(name) ||
        prefixes.some((prefix) => name.startsWith(prefix)))
    ) {
      selected[name] = value;
    }
  }
  return selected;
}

function connectorSecretReferences(environment) {
  const configured = environment.KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES;
  if (!configured?.trim()) return [];
  const references = configured
    .split(",")
    .map((reference) => reference.trim())
    .filter(Boolean);
  if (references.some((reference) => !CONNECTOR_SECRET_REFERENCE.test(reference))) {
    throw new Error(
      "KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES must contain only bounded uppercase variable names",
    );
  }
  if (
    references.some(
      (reference) =>
        BASE_CHILD_ENVIRONMENT_KEYS.has(reference) ||
        DOCKER_ENVIRONMENT_KEYS.has(reference) ||
        reference.startsWith("DOCKER_") ||
        COCOINDEX_ENVIRONMENT_KEYS.has(reference) ||
        COPILOT_CHILD_ENVIRONMENT_KEYS.has(reference) ||
        VITE_ENVIRONMENT_KEYS.has(reference) ||
        reference.startsWith("VITE_"),
    )
  ) {
    throw new Error(
      "Connector secret references must not overlap a non-Ktor child environment allowlist",
    );
  }
  return [...new Set(references)];
}

export function validateDotEnvFileSecurity(
  metadata,
  {
    platform = process.platform,
    currentUid = typeof process.getuid === "function" ? process.getuid() : undefined,
  } = {},
) {
  if (platform === "win32") return;
  const insecure =
    !Number.isInteger(metadata?.mode) ||
    (Number.isInteger(currentUid) && metadata?.uid !== currentUid) ||
    (metadata.mode & 0o077) !== 0;
  if (insecure) {
    const error = new Error(
      "The local .env must be owned by the current user and must not grant group or world access; run chmod 600 .env",
    );
    error.code = "INSECURE_DOTENV";
    throw error;
  }
}

/** Build least-privilege environments for each local child process. */
export function buildChildEnvironments(environment) {
  const connectorReferences = connectorSecretReferences(environment);
  const ktorKeys = new Set([
    ...KTOR_RUNTIME_ENVIRONMENT_KEYS,
    ...KTOR_APPLICATION_ENVIRONMENT_KEYS,
    ...COCOINDEX_WORKER_ENVIRONMENT_KEYS,
    "DATABASE_URL",
    "DATABASE_USER",
    "DATABASE_PASSWORD",
    "POSTGRES_URL",
    ...connectorReferences,
  ]);
  const docker = selectEnvironment(environment, DOCKER_ENVIRONMENT_KEYS, ["DOCKER_"]);
  // Prevent Compose from independently reloading the secret-bearing project .env.
  docker.COMPOSE_DISABLE_ENV_FILE = "1";

  return {
    docker,
    cocoIndex: selectEnvironment(environment, COCOINDEX_ENVIRONMENT_KEYS),
    ktor: selectEnvironment(environment, ktorKeys),
    vite: selectEnvironment(environment, VITE_ENVIRONMENT_KEYS, ["VITE_"]),
  };
}

export function parseStartupTimeout(value, defaultSeconds = 600) {
  if (value === undefined) return defaultSeconds * 1_000;
  if (!/^\d+$/.test(value)) {
    throw new Error(
      "KNOWLEDGE_DEV_STARTUP_TIMEOUT_SECONDS must be an integer between 10 and 3600",
    );
  }
  const seconds = Number(value);
  if (!Number.isSafeInteger(seconds) || seconds < 10 || seconds > 3_600) {
    throw new Error(
      "KNOWLEDGE_DEV_STARTUP_TIMEOUT_SECONDS must be an integer between 10 and 3600",
    );
  }
  return seconds * 1_000;
}

export function createStartupDeadline(timeoutMillis, nowMillis = Date.now()) {
  if (!Number.isSafeInteger(timeoutMillis) || timeoutMillis <= 0) {
    throw new Error("Startup timeout must be a positive integer number of milliseconds");
  }
  const deadline = nowMillis + timeoutMillis;
  if (!Number.isSafeInteger(deadline)) {
    throw new Error("Startup deadline is outside the supported time range");
  }
  return deadline;
}

export function remainingStartupMillis(deadlineMillis, nowMillis = Date.now()) {
  const remaining = deadlineMillis - nowMillis;
  if (!Number.isSafeInteger(remaining) || remaining <= 0) {
    throw new Error(STARTUP_DEADLINE_ERROR);
  }
  return remaining;
}

export function resolveLocalCocoIndex(value) {
  if (!value?.trim()) {
    throw new Error(
      "KNOWLEDGE_COCOINDEX_URL is required by the full development stack",
    );
  }

  let url;
  try {
    url = new URL(value.trim());
  } catch {
    throw new Error(
      "KNOWLEDGE_COCOINDEX_URL must be an absolute loopback HTTP URL",
    );
  }

  const hostname = url.hostname.replace(/^\[|\]$/g, "").toLowerCase();
  const loopbackHosts = new Set(["127.0.0.1", "localhost", "::1"]);
  if (
    url.protocol !== "http:" ||
    !loopbackHosts.has(hostname) ||
    url.username !== "" ||
    url.password !== "" ||
    url.search !== "" ||
    url.hash !== "" ||
    (url.pathname !== "" && url.pathname !== "/")
  ) {
    throw new Error(
      "KNOWLEDGE_COCOINDEX_URL must be an absolute loopback HTTP URL without credentials, a path, query, or fragment",
    );
  }

  return {
    baseUrl: url.origin,
    healthUrl: new URL("/health", url).href,
    embeddingsUrl: new URL("/v1/embeddings", url).href,
    searchUrl: new URL("/v1/search", url).href,
    host: hostname,
    port: Number(url.port || "80"),
  };
}

export function resolveLoopbackServiceOrigins(bindHost = "127.0.0.1") {
  const normalized = bindHost.trim().toLowerCase();
  const connectHost =
    normalized === "0.0.0.0"
      ? "127.0.0.1"
      : normalized === "::"
        ? "::1"
        : normalized;
  if (
    connectHost === "" ||
    /[\s/@?#]/.test(connectHost) ||
    (connectHost.includes(":") && connectHost !== "::1")
  ) {
    throw new Error("KNOWLEDGE_BIND_HOST is not a valid development bind host");
  }
  const urlHost = connectHost.includes(":") ? `[${connectHost}]` : connectHost;
  try {
    return {
      backend: new URL(`http://${urlHost}:8080`).origin,
      web: new URL(`http://${urlHost}:5173`).origin,
    };
  } catch {
    throw new Error("KNOWLEDGE_BIND_HOST is not a valid development bind host");
  }
}
