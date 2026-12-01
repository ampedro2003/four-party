import { useQueryClient } from "@tanstack/react-query";
import { session } from "../session/session";
import { Button, Logo, Screen, ui } from "../ui/components";
import v from "./verifying.module.css";

/**
 * Shown while the identity check runs. The app polls GET /v1/users/me (see useMe) and leaves this screen
 * by itself when the status changes; nothing here needs a button.
 */
export function Verifying() {
  return (
    <Screen label="Checking your details">
      <div className={ui.grow} />
      <div className={ui.stack} style={{ alignItems: "center", textAlign: "center" }}>
        <span className={v.pulse} aria-hidden="true">
          <Logo />
        </span>
        <h1 className={ui.title} aria-live="polite">
          Checking your details
        </h1>
        <p className={ui.lead}>This usually takes a few seconds. You can stay on this screen.</p>
      </div>
      <div className={ui.grow} />
    </Screen>
  );
}

export function Rejected() {
  const queryClient = useQueryClient();
  return (
    <Screen label="We couldn't verify you">
      <div className={ui.grow} />
      <div className={ui.stack} style={{ textAlign: "center" }}>
        <h1 className={ui.title}>We couldn't verify you</h1>
        <p className={ui.lead}>
          We weren't able to confirm your identity, so we can't open an account for you. Accounts
          are for people aged 18 and over.
        </p>
      </div>
      <div className={ui.grow} />
      <div className={ui.footer}>
        <Button
          onClick={() => {
            session.logOut();
            queryClient.clear();
          }}
        >
          Log out
        </Button>
      </div>
    </Screen>
  );
}
