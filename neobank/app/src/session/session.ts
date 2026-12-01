import { useSyncExternalStore } from "react";

/**
 * The access token (ADR 0007, ADR 0013): kept in memory and in sessionStorage, so a reload keeps you
 * logged in but closing the tab logs you out. A real app would prefer an httpOnly cookie.
 */
const KEY = "cais.token";
let token: string | null = readStored();
const listeners = new Set<() => void>();

function readStored(): string | null {
  try {
    return sessionStorage.getItem(KEY);
  } catch {
    return null;
  }
}

function emit() {
  for (const listener of listeners) listener();
}

export const session = {
  token: () => token,
  logIn(newToken: string) {
    token = newToken;
    try {
      sessionStorage.setItem(KEY, newToken);
    } catch {
      // Storage unavailable (some private modes): memory only.
    }
    emit();
  },
  logOut() {
    token = null;
    try {
      sessionStorage.removeItem(KEY);
    } catch {
      // Nothing stored.
    }
    emit();
  },
  subscribe(listener: () => void) {
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
    };
  },
};

export function useToken(): string | null {
  return useSyncExternalStore(session.subscribe, session.token, session.token);
}
