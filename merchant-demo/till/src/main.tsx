import "@fontsource-variable/inter";
import "./till.css";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { Done } from "./Done";
import { Till } from "./Till";

const root = document.getElementById("root");
if (!root) throw new Error("No #root element");

const done = window.location.pathname.replace(/\/$/, "") === "/done";

createRoot(root).render(
  <StrictMode>
    {done ? (
      <Done sessionId={new URLSearchParams(window.location.search).get("session")} />
    ) : (
      <Till navigate={(url) => window.location.assign(url)} />
    )}
  </StrictMode>,
);
