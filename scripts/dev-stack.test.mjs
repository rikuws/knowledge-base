import assert from "node:assert/strict";
import { getEventListeners } from "node:events";
import test from "node:test";

import {
  abortableDelay,
  buildChildEnvironments,
  createStartupDeadline,
  mergeEnvironment,
  parseDotEnv,
  parseStartupTimeout,
  remainingStartupMillis,
  resolveLocalCocoIndex,
  resolveLoopbackServiceOrigins,
  validateDotEnvFileSecurity,
} from "./dev-stack-lib.mjs";

test("abortableDelay removes its listener after resolving or aborting", async () => {
  const completed = new AbortController();
  await abortableDelay(1, completed.signal);
  assert.equal(getEventListeners(completed.signal, "abort").length, 0);

  const cancelled = new AbortController();
  const cancellation = new Error("cancelled");
  const pending = abortableDelay(10_000, cancelled.signal);
  assert.equal(getEventListeners(cancelled.signal, "abort").length, 1);
  cancelled.abort(cancellation);
  await assert.rejects(pending, (error) => error === cancellation);
  assert.equal(getEventListeners(cancelled.signal, "abort").length, 0);
});

test("parseDotEnv reads comments, exports, quotes, and empty values", () => {
  const parsed = parseDotEnv(`
# local configuration
PLAIN=value
export SPACED = value with spaces   # comment
SINGLE='literal # value'
DOUBLE="line\\nquoted\\" value"
EMPTY=
`);

  assert.deepEqual({ ...parsed }, {
    PLAIN: "value",
    SPACED: "value with spaces",
    SINGLE: "literal # value",
    DOUBLE: 'line\nquoted" value',
    EMPTY: "",
  });
});

test("parseDotEnv treats shell syntax as inert data", () => {
  const parsed = parseDotEnv(
    'COMMAND="$(touch /tmp/should-not-exist)"\nREFERENCE="${UNEXPANDED}"\n',
  );

  assert.equal(parsed.COMMAND, "$(touch /tmp/should-not-exist)");
  assert.equal(parsed.REFERENCE, "${UNEXPANDED}");
});

test("parseDotEnv rejects malformed assignments without echoing their content", () => {
  assert.throws(
    () => parseDotEnv("valid=value\nnot an assignment\n"),
    /Invalid \.env syntax at line 2/,
  );
  assert.throws(() => parseDotEnv('KEY="unterminated\n'), /line 1/);
});

test("mergeEnvironment preserves exported values, including empty values", () => {
  const merged = mergeEnvironment(
    { SHARED: "exported", EXPLICITLY_EMPTY: "" },
    { SHARED: "file", FILE_ONLY: "loaded", EXPLICITLY_EMPTY: "file" },
  );

  assert.deepEqual({ ...merged }, {
    SHARED: "exported",
    FILE_ONLY: "loaded",
    EXPLICITLY_EMPTY: "",
  });
});

test("resolveLocalCocoIndex accepts only a local service URL", () => {
  assert.deepEqual(resolveLocalCocoIndex("http://127.0.0.1:8091/"), {
    baseUrl: "http://127.0.0.1:8091",
    healthUrl: "http://127.0.0.1:8091/health",
    embeddingsUrl: "http://127.0.0.1:8091/v1/embeddings",
    searchUrl: "http://127.0.0.1:8091/v1/search",
    host: "127.0.0.1",
    port: 8091,
  });
  assert.throws(() => resolveLocalCocoIndex("https://example.com"), /loopback/);
  assert.throws(
    () => resolveLocalCocoIndex("http://user:secret@127.0.0.1:8091"),
    /without credentials/,
  );
});

test("launcher-only timeout is bounded", () => {
  assert.equal(parseStartupTimeout(undefined), 600_000);
  assert.equal(parseStartupTimeout("45"), 45_000);
  assert.throws(() => parseStartupTimeout("9"), /between 10 and 3600/);
  assert.throws(() => parseStartupTimeout("1.5"), /between 10 and 3600/);
});

test("one absolute startup deadline shares its remaining budget across phases", () => {
  const deadline = createStartupDeadline(10_000, 1_000);
  assert.equal(deadline, 11_000);
  assert.equal(remainingStartupMillis(deadline, 4_000), 7_000);
  assert.equal(remainingStartupMillis(deadline, 10_999), 1);
  assert.throws(
    () => remainingStartupMillis(deadline, 11_000),
    /did not become ready before the startup deadline/,
  );
});

test("child environments expose only the values required by each process", () => {
  const environments = buildChildEnvironments({
    PATH: "/runtime/bin",
    HOME: "/runtime/home",
    DOCKER_HOST: "unix:///runtime/docker.sock",
    COMPOSE_FILE: "docker-compose.yml",
    COMPOSE_ENV_FILES: "secret.env",
    POSTGRES_URL: "postgresql://indexer-secret",
    DATABASE_URL: "jdbc:postgresql://backend",
    DATABASE_USER: "backend-user",
    DATABASE_PASSWORD: "backend-password",
    KNOWLEDGE_STORAGE: "postgres",
    KNOWLEDGE_BIND_HOST: "127.0.0.1",
    KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS: "2700",
    KNOWLEDGE_API_PROXY_TARGET: "http://127.0.0.1:8080",
    KNOWLEDGE_UNREFERENCED_SECRET: "must-not-propagate",
    KNOWLEDGE_AI_API_KEY: "model-secret",
    KNOWLEDGE_EMBEDDING_BASE_URL: "http://127.0.0.1:8091/v1",
    KNOWLEDGE_EMBEDDING_MODEL:
      "ibm-granite/granite-embedding-311m-multilingual-r2",
    KNOWLEDGE_EMBEDDING_REVISION:
      "44399559930365213510b1ee2eb15ded83374f0e",
    KNOWLEDGE_EMBEDDING_DIMENSIONS: "768",
    KNOWLEDGE_EMBEDDING_GENERATION:
      "ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768",
    KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT:
      "granite-retrieval-document-v1",
    KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT: "granite-retrieval-query-v1",
    KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS: "120",
    KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS: "30",
    KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS: "10",
    KNOWLEDGE_COCOINDEX_TOKEN: "sidecar-secret",
    KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES:
      "SLACK_BOT_TOKEN,ATLASSIAN_API_TOKEN",
    SLACK_BOT_TOKEN: "slack-secret",
    ATLASSIAN_API_TOKEN: "atlassian-secret",
    UNREFERENCED_SECRET: "must-not-propagate",
    COCOINDEX_DB: "/runtime/cocoindex.db",
    GRANITE_EMBED_MODEL: "ibm-granite/granite-embedding-311m-multilingual-r2",
    GRANITE_EMBED_REVISION: "44399559930365213510b1ee2eb15ded83374f0e",
    GRANITE_EMBED_DEVICE: "mps",
    GRANITE_EMBED_BATCH_SIZE: "8",
    HF_TOKEN: "model-download-secret",
    HUGGING_FACE_HUB_TOKEN: "legacy-model-download-secret",
    HF_HUB_DISABLE_TELEMETRY: "1",
    DO_NOT_TRACK: "1",
    VITE_PUBLIC_LABEL: "browser-safe",
  });

  assert.deepEqual({ ...environments.docker }, {
    PATH: "/runtime/bin",
    HOME: "/runtime/home",
    DOCKER_HOST: "unix:///runtime/docker.sock",
    COMPOSE_FILE: "docker-compose.yml",
    COMPOSE_DISABLE_ENV_FILE: "1",
  });
  assert.deepEqual({ ...environments.cocoIndex }, {
    PATH: "/runtime/bin",
    HOME: "/runtime/home",
    POSTGRES_URL: "postgresql://indexer-secret",
    KNOWLEDGE_COCOINDEX_TOKEN: "sidecar-secret",
    COCOINDEX_DB: "/runtime/cocoindex.db",
    GRANITE_EMBED_MODEL: "ibm-granite/granite-embedding-311m-multilingual-r2",
    GRANITE_EMBED_REVISION: "44399559930365213510b1ee2eb15ded83374f0e",
    GRANITE_EMBED_DEVICE: "mps",
    GRANITE_EMBED_BATCH_SIZE: "8",
    HF_TOKEN: "model-download-secret",
    HUGGING_FACE_HUB_TOKEN: "legacy-model-download-secret",
    HF_HUB_DISABLE_TELEMETRY: "1",
    DO_NOT_TRACK: "1",
  });
  assert.deepEqual({ ...environments.vite }, {
    PATH: "/runtime/bin",
    HOME: "/runtime/home",
    KNOWLEDGE_BIND_HOST: "127.0.0.1",
    KNOWLEDGE_API_PROXY_TARGET: "http://127.0.0.1:8080",
    VITE_PUBLIC_LABEL: "browser-safe",
  });
  assert.deepEqual({ ...environments.ktor }, {
    PATH: "/runtime/bin",
    HOME: "/runtime/home",
    POSTGRES_URL: "postgresql://indexer-secret",
    DATABASE_URL: "jdbc:postgresql://backend",
    DATABASE_USER: "backend-user",
    DATABASE_PASSWORD: "backend-password",
    KNOWLEDGE_STORAGE: "postgres",
    KNOWLEDGE_BIND_HOST: "127.0.0.1",
    KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS: "2700",
    KNOWLEDGE_AI_API_KEY: "model-secret",
    KNOWLEDGE_EMBEDDING_BASE_URL: "http://127.0.0.1:8091/v1",
    KNOWLEDGE_EMBEDDING_MODEL:
      "ibm-granite/granite-embedding-311m-multilingual-r2",
    KNOWLEDGE_EMBEDDING_REVISION:
      "44399559930365213510b1ee2eb15ded83374f0e",
    KNOWLEDGE_EMBEDDING_DIMENSIONS: "768",
    KNOWLEDGE_EMBEDDING_GENERATION:
      "ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768",
    KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT:
      "granite-retrieval-document-v1",
    KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT: "granite-retrieval-query-v1",
    KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS: "120",
    KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS: "30",
    KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS: "10",
    KNOWLEDGE_COCOINDEX_TOKEN: "sidecar-secret",
    KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES:
      "SLACK_BOT_TOKEN,ATLASSIAN_API_TOKEN",
    SLACK_BOT_TOKEN: "slack-secret",
    ATLASSIAN_API_TOKEN: "atlassian-secret",
    COCOINDEX_DB: "/runtime/cocoindex.db",
    GRANITE_EMBED_MODEL: "ibm-granite/granite-embedding-311m-multilingual-r2",
    GRANITE_EMBED_REVISION: "44399559930365213510b1ee2eb15ded83374f0e",
    GRANITE_EMBED_DEVICE: "mps",
    GRANITE_EMBED_BATCH_SIZE: "8",
    HF_TOKEN: "model-download-secret",
    HUGGING_FACE_HUB_TOKEN: "legacy-model-download-secret",
    HF_HUB_DISABLE_TELEMETRY: "1",
    DO_NOT_TRACK: "1",
  });
  for (const environment of Object.values(environments)) {
    assert.equal(environment.UNREFERENCED_SECRET, undefined);
    assert.equal(environment.KNOWLEDGE_UNREFERENCED_SECRET, undefined);
  }
});

test("connector secret environment names are validated without exposing values", () => {
  assert.throws(
    () =>
      buildChildEnvironments({
        KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES: "VALID_SECRET,not-valid",
        VALID_SECRET: "private-value",
      }),
    (error) =>
      /bounded uppercase variable names/.test(error.message) &&
      !error.message.includes("private-value"),
  );
  for (const reference of [
    "PATH",
    "DOCKER_AUTH_CONFIG",
    "HF_TOKEN",
    "COPILOT_HOME",
    "VITE_ATLASSIAN_TOKEN",
  ]) {
    assert.throws(
      () =>
        buildChildEnvironments({
          KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES: reference,
          [reference]: "private-value",
        }),
      (error) =>
        /must not overlap a non-Ktor child environment allowlist/.test(error.message) &&
        !error.message.includes("private-value"),
    );
  }
});

test("dotenv security rejects foreign ownership and group or world access", () => {
  assert.doesNotThrow(() =>
    validateDotEnvFileSecurity(
      { mode: 0o100600, uid: 501 },
      { platform: "darwin", currentUid: 501 },
    ),
  );
  assert.throws(
    () =>
      validateDotEnvFileSecurity(
        { mode: 0o100644, uid: 501 },
        { platform: "linux", currentUid: 501 },
      ),
    /chmod 600/,
  );
  assert.throws(
    () =>
      validateDotEnvFileSecurity(
        { mode: 0o100600, uid: 502 },
        { platform: "darwin", currentUid: 501 },
      ),
    /owned by the current user/,
  );
  assert.doesNotThrow(() =>
    validateDotEnvFileSecurity(
      { mode: 0o100666, uid: 502 },
      { platform: "win32", currentUid: undefined },
    ),
  );
});

test("wildcard bind addresses are probed through loopback", () => {
  assert.deepEqual(resolveLoopbackServiceOrigins("0.0.0.0"), {
    backend: "http://127.0.0.1:8080",
    web: "http://127.0.0.1:5173",
  });
  assert.deepEqual(resolveLoopbackServiceOrigins("::"), {
    backend: "http://[::1]:8080",
    web: "http://[::1]:5173",
  });
});
