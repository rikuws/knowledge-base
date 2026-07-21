import { describe, expect, it } from "vitest";
import {
  isActiveSyncStatus,
  isSyncInProgressStatus,
  isUnsuccessfulSyncStatus,
  syncFailureMessage,
} from "./knowledge-utils.js";

describe("source synchronization display helpers", () => {
  it("keeps queued, running, and source-level syncing states active", () => {
    expect(isActiveSyncStatus("queued")).toBe(true);
    expect(isActiveSyncStatus("running")).toBe(true);
    expect(isActiveSyncStatus("succeeded")).toBe(false);
    expect(isSyncInProgressStatus("queued")).toBe(true);
    expect(isSyncInProgressStatus("running")).toBe(true);
    expect(isSyncInProgressStatus("syncing")).toBe(true);
    expect(isSyncInProgressStatus("degraded")).toBe(false);
    expect(isUnsuccessfulSyncStatus("failed")).toBe(true);
    expect(isUnsuccessfulSyncStatus("cancelled")).toBe(true);
    expect(isUnsuccessfulSyncStatus("succeeded")).toBe(false);
  });

  it("maps allowlisted failure codes without echoing unknown details", () => {
    expect(syncFailureMessage({ failureCode: "connector.http.rate_limit" }))
      .toContain("rate-limited");
    expect(syncFailureMessage({ failureCode: "sync.run.timeout" }))
      .toContain("maximum runtime");

    const unknown = syncFailureMessage({
      failureCode: "secret-token-from-upstream",
      failureStage: "upstream payload",
    });
    expect(unknown).toBe("Synchronization failed. Inspect operator logs, then retry.");
    expect(unknown).not.toContain("secret-token-from-upstream");
  });
});
