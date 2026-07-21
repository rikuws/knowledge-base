#!/usr/bin/env node

import { constants as filesystemConstants } from "node:fs";
import { access, open } from "node:fs/promises";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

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

const projectRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const stopGraceMillis = 5_000;

function deferred() {
  let resolve;
  const promise = new Promise((resolvePromise) => {
    resolve = resolvePromise;
  });
  return { promise, resolve };
}

async function fetchWithTimeout(url, options, signal) {
  const requestController = new AbortController();
  const abortRequest = () => requestController.abort(signal.reason);
  signal.addEventListener("abort", abortRequest, { once: true });
  const timer = setTimeout(
    () => requestController.abort(new Error("Health request timed out")),
    5_000,
  );
  try {
    return await fetch(url, { ...options, signal: requestController.signal });
  } finally {
    clearTimeout(timer);
    signal.removeEventListener("abort", abortRequest);
  }
}

async function waitForJsonEndpoint({
  label,
  url,
  timeoutMillis,
  signal,
  request = {},
  accepts,
}) {
  const deadline = Date.now() + timeoutMillis;
  let lastStatus;

  while (Date.now() < deadline) {
    if (signal.aborted) throw signal.reason;
    try {
      const response = await fetchWithTimeout(url, request, signal);
      lastStatus = response.status;
      if (response.ok) {
        const payload = await response.json().catch(() => null);
        if (accepts(payload)) return;
      } else {
        await response.body?.cancel().catch(() => {});
      }
    } catch {
      if (signal.aborted) throw signal.reason;
    }
    await abortableDelay(500, signal);
  }

  const status = lastStatus ? ` (last HTTP status ${lastStatus})` : "";
  throw new Error(`${label} did not become ready before the startup deadline${status}`);
}

function signalProcessGroup(child, signal) {
  if (!child.pid) return;
  try {
    if (process.platform === "win32") child.kill(signal);
    else process.kill(-child.pid, signal);
  } catch (error) {
    if (error?.code !== "ESRCH") throw error;
  }
}

class ProcessSupervisor {
  constructor() {
    this.entries = [];
    this.stopping = false;
    this.failureEvent = deferred();
  }

  get failure() {
    return this.failureEvent.promise;
  }

  get hasActiveChildren() {
    return this.entries.some((entry) => !entry.done);
  }

  start(
    label,
    command,
    args,
    { cwd = projectRoot, daemon = true, environment } = {},
  ) {
    if (!environment) throw new Error(`${label} has no child environment`);
    const completion = deferred();
    const child = spawn(command, args, {
      cwd,
      env: environment,
      stdio: "inherit",
      detached: process.platform !== "win32",
      windowsHide: true,
    });
    const entry = { child, completion: completion.promise, daemon, done: false, label };
    this.entries.push(entry);

    const finish = (result) => {
      if (entry.done) return;
      entry.done = true;
      completion.resolve(result);
      if (!daemon || this.stopping) return;

      let detail;
      if (result.errorCode) detail = `could not be started (${result.errorCode})`;
      else if (result.signal) detail = `exited after ${result.signal}`;
      else detail = `exited with code ${result.code ?? "unknown"}`;
      this.failureEvent.resolve({
        type: "failure",
        error: new Error(`${label} ${detail}`),
      });
    };

    child.once("error", (error) => finish({ errorCode: error?.code || "spawn_error" }));
    child.once("exit", (code, signal) => finish({ code, signal }));
    return completion.promise;
  }

  async waitForEntries(entries, timeoutMillis) {
    const pending = entries.filter((entry) => !entry.done);
    if (pending.length === 0) return;
    await new Promise((resolve) => {
      let remaining = pending.length;
      const timer = setTimeout(resolve, timeoutMillis);
      for (const entry of pending) {
        entry.completion.then(() => {
          remaining -= 1;
          if (remaining === 0) {
            clearTimeout(timer);
            resolve();
          }
        });
      }
    });
  }

  async stop() {
    if (this.stopping) return;
    this.stopping = true;
    let active = this.entries.filter((entry) => !entry.done);
    for (const entry of active) signalProcessGroup(entry.child, "SIGTERM");
    await this.waitForEntries(active, stopGraceMillis);

    active = this.entries.filter((entry) => !entry.done);
    for (const entry of active) signalProcessGroup(entry.child, "SIGKILL");
    await this.waitForEntries(active, 2_000);
  }
}

async function requireLocalRuntime(pathname, message, mode = filesystemConstants.R_OK) {
  try {
    await access(pathname, mode);
  } catch {
    throw new Error(message);
  }
}

async function loadDevelopmentEnvironment() {
  let file;
  let contents;
  try {
    file = await open(path.join(projectRoot, ".env"), "r");
  } catch (error) {
    if (error?.code === "ENOENT") {
      throw new Error("Missing .env; copy .env.example to .env and configure it first");
    }
    throw new Error("The local .env file could not be read");
  }
  try {
    validateDotEnvFileSecurity(await file.stat());
    contents = await file.readFile("utf8");
  } catch (error) {
    if (error?.code === "INSECURE_DOTENV") throw error;
    throw new Error("The local .env file could not be read");
  } finally {
    await file.close().catch(() => {});
  }
  return mergeEnvironment(process.env, parseDotEnv(contents));
}

function requestedShutdown(signal) {
  const error = new Error(`Development stack stopped by ${signal}`);
  error.requestedSignal = signal;
  return error;
}

async function raceOperationalEvent(work, supervisor, shutdown) {
  const outcome = await Promise.race([
    work.then((value) => ({ type: "complete", value })),
    supervisor.failure,
    shutdown.promise,
  ]);
  if (outcome.type === "failure") throw outcome.error;
  if (outcome.type === "signal") throw requestedShutdown(outcome.signal);
  return outcome.value;
}

async function raceStartupEvent(work, supervisor, shutdown, deadlineMillis) {
  const timeoutMillis = remainingStartupMillis(deadlineMillis);
  let timer;
  const deadline = new Promise((resolve) => {
    timer = setTimeout(
      () =>
        resolve({
          type: "failure",
          error: new Error(
            "Development stack did not become ready before the startup deadline",
          ),
        }),
      timeoutMillis,
    );
  });
  try {
    const outcome = await Promise.race([
      work.then((value) => ({ type: "complete", value })),
      supervisor.failure,
      shutdown.promise,
      deadline,
    ]);
    if (outcome.type === "failure") throw outcome.error;
    if (outcome.type === "signal") throw requestedShutdown(outcome.signal);
    return outcome.value;
  } finally {
    clearTimeout(timer);
  }
}

async function main() {
  const shutdown = deferred();
  const readinessController = new AbortController();
  const signalHandlers = new Map();
  for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) {
    const handler = () => shutdown.resolve({ type: "signal", signal });
    signalHandlers.set(signal, handler);
    process.on(signal, handler);
  }

  let supervisor;
  let exitCode = 0;
  try {
    const environment = await loadDevelopmentEnvironment();
    const storage = (environment.KNOWLEDGE_STORAGE || "memory").trim().toLowerCase();
    if (storage !== "postgres") {
      throw new Error(
        "npm run dev requires KNOWLEDGE_STORAGE=postgres; use the documented manual memory-mode loop instead",
      );
    }

    const timeoutMillis = parseStartupTimeout(
      environment.KNOWLEDGE_DEV_STARTUP_TIMEOUT_SECONDS,
    );
    const cocoIndex = resolveLocalCocoIndex(environment.KNOWLEDGE_COCOINDEX_URL);
    const origins = resolveLoopbackServiceOrigins(environment.KNOWLEDGE_BIND_HOST);
    const graniteModel =
      environment.GRANITE_EMBED_MODEL ||
      "ibm-granite/granite-embedding-311m-multilingual-r2";
    const graniteRevision =
      environment.GRANITE_EMBED_REVISION ||
      "44399559930365213510b1ee2eb15ded83374f0e";
    const childEnvironments = buildChildEnvironments(environment);
    const indexerExecutable = path.join(
      projectRoot,
      ".venv-indexer",
      "bin",
      "knowledge-code-indexer",
    );
    const gradleWrapper = path.join(projectRoot, "gradlew");
    const viteEntrypoint = path.join(
      projectRoot,
      "apps",
      "web",
      "node_modules",
      "vite",
      "bin",
      "vite.js",
    );
    await Promise.all([
      requireLocalRuntime(
        indexerExecutable,
        "The CocoIndex environment is missing; run npm run indexer:setup",
        filesystemConstants.X_OK,
      ),
      requireLocalRuntime(
        gradleWrapper,
        "The Gradle wrapper is not executable",
        filesystemConstants.X_OK,
      ),
      requireLocalRuntime(
        viteEntrypoint,
        "Web dependencies are missing; run npm run web:setup",
      ),
    ]);

    const startupDeadline = createStartupDeadline(timeoutMillis);
    supervisor = new ProcessSupervisor();
    console.log("[dev] Starting PostgreSQL and waiting for its container health check...");
    const composeWaitSeconds = Math.max(
      1,
      Math.ceil(remainingStartupMillis(startupDeadline) / 1_000),
    );
    const databaseResult = await raceStartupEvent(
      supervisor.start(
        "PostgreSQL startup",
        "docker",
        [
          "compose",
          "up",
          "--detach",
          "--wait",
          "--wait-timeout",
          String(composeWaitSeconds),
          "postgres",
        ],
        { daemon: false, environment: childEnvironments.docker },
      ),
      supervisor,
      shutdown,
      startupDeadline,
    );
    if (databaseResult.errorCode || databaseResult.signal || databaseResult.code !== 0) {
      throw new Error("PostgreSQL did not start successfully through Docker Compose");
    }

    console.log("[dev] Starting the pinned Granite embedding and CocoIndex service...");
    supervisor.start(
      "CocoIndex",
      indexerExecutable,
      ["serve", "--host", cocoIndex.host, "--port", String(cocoIndex.port)],
      { environment: childEnvironments.cocoIndex },
    );

    await raceStartupEvent(
      waitForJsonEndpoint({
        label: "Granite embedding health check",
        url: cocoIndex.healthUrl,
        timeoutMillis: remainingStartupMillis(startupDeadline),
        signal: readinessController.signal,
        accepts: (payload) =>
          payload?.status === "ok" &&
          payload?.ready === true &&
          payload?.warm === true &&
          payload?.indexer === "cocoindex" &&
          payload?.model === graniteModel &&
          payload?.revision === graniteRevision &&
          payload?.nativeDimensions === 768 &&
          Array.isArray(payload?.supportedDimensions) &&
          payload.supportedDimensions.includes(384) &&
          payload.supportedDimensions.includes(768),
      }),
      supervisor,
      shutdown,
      startupDeadline,
    );

    console.log("[dev] Granite is ready; starting Ktor and Vite...");
    supervisor.start("Ktor", gradleWrapper, [":backend:run"], {
      environment: childEnvironments.ktor,
    });
    supervisor.start(
      "Vite",
      process.execPath,
      [viteEntrypoint, "--strictPort"],
      {
        cwd: path.join(projectRoot, "apps", "web"),
        environment: childEnvironments.vite,
      },
    );

    const serviceReadinessMillis = remainingStartupMillis(startupDeadline);
    await raceStartupEvent(
      Promise.all([
        waitForJsonEndpoint({
          label: "Ktor readiness check",
          url: `${origins.backend}/health/ready`,
          timeoutMillis: serviceReadinessMillis,
          signal: readinessController.signal,
          accepts: (payload) => payload?.status === "ready",
        }),
        waitForJsonEndpoint({
          label: "Vite health check",
          url: origins.web,
          timeoutMillis: serviceReadinessMillis,
          signal: readinessController.signal,
          accepts: () => true,
        }),
      ]),
      supervisor,
      shutdown,
      startupDeadline,
    );

    const token = environment.KNOWLEDGE_COCOINDEX_TOKEN?.trim();
    const headers = { "content-type": "application/json" };
    if (token) headers.authorization = `Bearer ${token}`;
    const semanticProbeMillis = remainingStartupMillis(startupDeadline);
    await raceStartupEvent(
      waitForJsonEndpoint({
        label: "CocoIndex semantic search probe",
        url: cocoIndex.searchUrl,
        timeoutMillis: semanticProbeMillis,
        signal: readinessController.signal,
        request: {
          method: "POST",
          headers,
          body: JSON.stringify({
            query: "development readiness",
            sourceIds: ["dev-stack-readiness"],
            principalIds: ["*"],
            topK: 1,
          }),
        },
        accepts: (payload) => Array.isArray(payload?.hits),
      }),
      supervisor,
      shutdown,
      startupDeadline,
    );

    console.log(`[dev] Ready: web ${origins.web}`);
    console.log(`[dev] Ready: backend ${origins.backend}`);
    console.log(
      `[dev] Ready: Granite/CocoIndex ${cocoIndex.baseUrl} (model identity and semantic search verified)`,
    );
    console.log("[dev] Press Ctrl-C to stop application processes.");

    const terminalEvent = await Promise.race([supervisor.failure, shutdown.promise]);
    if (terminalEvent.type === "failure") throw terminalEvent.error;
    throw requestedShutdown(terminalEvent.signal);
  } catch (error) {
    if (error?.requestedSignal) {
      exitCode = error.requestedSignal === "SIGINT" ? 130 : 143;
    } else {
      exitCode = 1;
      console.error(`[dev] ${error?.message || "Development stack failed"}`);
    }
  } finally {
    readinessController.abort(new Error("Development stack is stopping"));
    if (supervisor?.hasActiveChildren) {
      console.log("[dev] Stopping application processes...");
      await supervisor.stop();
    }
    for (const [signal, handler] of signalHandlers) process.off(signal, handler);
  }

  process.exitCode = exitCode;
}

await main();
