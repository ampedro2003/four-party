/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// The merchant dashboard (PR4) calls the merchant API (/v1/...) on its own origin; Vite forwards it
// to the processor, so the processor needs no CORS configuration. Compose does the same with a proxy.
const processor = process.env.PROCESSOR_URL ?? "http://localhost:8082";

export default defineConfig({
  plugins: [react()],
  server: { port: 5176, proxy: { "/v1": processor } },
  preview: { port: 5176, proxy: { "/v1": processor } },
  test: {
    environment: "jsdom",
    setupFiles: ["src/test-setup.ts"],
    include: ["src/**/*.test.{ts,tsx}"],
  },
});
