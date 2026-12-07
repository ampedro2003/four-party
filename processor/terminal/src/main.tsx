import "@fontsource-variable/inter";
import "./terminal.css";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { sessionFromLocation } from "./api/client";
import { Terminal } from "./Terminal";

const root = document.getElementById("root");
if (!root) throw new Error("No #root element");

const session = sessionFromLocation(window.location);

createRoot(root).render(
  <StrictMode>
    {session ? (
      <Terminal id={session.id} token={session.token} />
    ) : (
      <main className="t-device">
        <div className="t-screen">
          <p className="t-title">Mooring terminal</p>
          <p className="t-muted">Open the payment link the shop gave you.</p>
        </div>
      </main>
    )}
  </StrictMode>,
);
