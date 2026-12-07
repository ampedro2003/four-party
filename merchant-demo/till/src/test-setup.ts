import "@testing-library/jest-dom/vitest";
import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

// Unmount what each test rendered (automatic only when Vitest globals are on, and they're off here).
afterEach(cleanup);
