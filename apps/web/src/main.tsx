import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import "@fontsource-variable/inter/index.css";
import "@fontsource-variable/jetbrains-mono/index.css";
import "@fontsource-variable/newsreader/index.css";
import { App } from "./App";
import { applyBrandConfig, loadBrandConfig } from "./branding";
import "./styles.css";
import "./lean.css";

async function startApplication(): Promise<void> {
  const brandConfig = await loadBrandConfig();
  applyBrandConfig(brandConfig);

  const root = document.getElementById("root");
  if (!root) throw new Error("The application root element is missing.");
  createRoot(root).render(
    <StrictMode>
      <App brand={brandConfig} />
    </StrictMode>,
  );
}

void startApplication();
