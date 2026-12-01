import { type FormEvent, useState } from "react";
import { api, call } from "../api/client";
import { messageFor } from "../api/messages";
import { session } from "../session/session";
import { Button, Field, Notice, Screen, TopBar, ui } from "../ui/components";

export function LogIn() {
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [notice, setNotice] = useState<string>();
  const [busy, setBusy] = useState(false);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!email.trim() || !password) {
      setNotice("Enter your email and password.");
      return;
    }
    setBusy(true);
    setNotice(undefined);
    try {
      const login = await call(api.POST("/v1/sessions", { body: { email, password } }));
      session.logIn(login.accessToken);
    } catch (error) {
      setNotice(messageFor(error));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Screen label="Log in">
      <TopBar />
      <form className={ui.stack} style={{ flex: 1 }} onSubmit={submit} noValidate>
        <h1 className={ui.title}>Welcome back</h1>
        <Field
          label="Email"
          type="email"
          autoComplete="email"
          inputMode="email"
          value={email}
          onChange={(event) => setEmail(event.target.value)}
          autoFocus
        />
        <Field
          label="Password"
          type="password"
          autoComplete="current-password"
          value={password}
          onChange={(event) => setPassword(event.target.value)}
        />
        {notice && <Notice>{notice}</Notice>}
        <div className={ui.footer}>
          <Button type="submit" variant="primary" busy={busy}>
            {busy ? "Logging in…" : "Log in"}
          </Button>
        </div>
      </form>
    </Screen>
  );
}
