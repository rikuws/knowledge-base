import { configDefaults, defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

const apiProxyTarget = process.env["KNOWLEDGE_API_PROXY_TARGET"] || "http://127.0.0.1:8080";

export default defineConfig({
  optimizeDeps: {
    include: ["react", "react-dom/client"],
  },
  server: {
    host: process.env["KNOWLEDGE_BIND_HOST"] || "127.0.0.1",
    allowedHosts: ["terminal.local"],
    warmup: {
      clientFiles: ["./src/main.tsx"],
    },
    proxy: {
      "/api": apiProxyTarget,
      "/health": apiProxyTarget,
      "/mcp": apiProxyTarget,
    },
  },
  plugins: [react()],
  test: {
    exclude: [...configDefaults.exclude, "e2e/**"],
    coverage: {
      provider: "v8",
      reportsDirectory: "coverage",
      reporter: ["text", "json-summary", "html", "lcov"],
      include: ["src/**/*.{ts,tsx}"],
      exclude: ["src/**/*.test.{ts,tsx}"],
      thresholds: {
        lines: 75,
        statements: 72,
        functions: 69,
        branches: 67,
      },
    },
  },
});
