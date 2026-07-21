import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

const apiProxyTarget = process.env.KNOWLEDGE_API_PROXY_TARGET || "http://127.0.0.1:8080";

export default defineConfig({
  optimizeDeps: {
    include: ["react", "react-dom/client"],
  },
  server: {
    host: process.env.KNOWLEDGE_BIND_HOST || "127.0.0.1",
    allowedHosts: ["terminal.local"],
    warmup: {
      clientFiles: ["./src/main.jsx"],
    },
    proxy: {
      "/api": apiProxyTarget,
      "/health": apiProxyTarget,
      "/mcp": apiProxyTarget,
    },
  },
  plugins: [react()],
});
