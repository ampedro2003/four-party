import { defineConfig, devices } from "@playwright/test";

/**
 * End-to-end: the whole N1 demo in a real browser, against the real backend (ADR 0013).
 * The backend must already be running on :8080 with its database (see neobank/CLAUDE.md); Playwright
 * starts the app itself. Two projects run the same journey in the dark and the light theme.
 */
export default defineConfig({
  testDir: "e2e",
  timeout: 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  reporter: process.env.CI ? [["github"], ["html", { open: "never" }]] : "list",
  use: {
    baseURL: "http://localhost:5174",
    ...devices["Pixel 7"],
    trace: "retain-on-failure",
  },
  projects: [
    { name: "dark", use: { colorScheme: "dark" } },
    { name: "light", use: { colorScheme: "light" } },
  ],
  webServer: {
    // The production build, as it would ship; `vite preview` proxies /v1 like the dev server.
    command: "pnpm build && pnpm exec vite preview --port 5174 --strictPort",
    timeout: 120_000,
    url: "http://localhost:5174",
    reuseExistingServer: !process.env.CI,
  },
});
