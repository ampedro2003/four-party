import { type FormEvent, useState } from "react";
import { ApiError, api, call, isAmbiguous, newIdempotencyKey } from "../api/client";
import { messageFor } from "../api/messages";
import { session } from "../session/session";
import { Button, Field, Notice, Screen, TopBar, ui } from "../ui/components";

type Form = {
  email: string;
  password: string;
  firstName: string;
  lastName: string;
  dateOfBirth: string;
};

/** Which step shows each field, so an error from the API can take the user back to it. */
const STEP_OF: Record<keyof Form, number> = {
  email: 0,
  password: 0,
  firstName: 1,
  lastName: 1,
  dateOfBirth: 2,
};
const STEPS = ["Create your login", "What's your name?", "When were you born?"];

/**
 * Sign up in three short steps, then log straight in.
 *
 * Idempotency: one key per attempt. If the answer is lost (network, 5xx), the user may already exist,
 * so the form locks (no edits, no Back) and "Try again" resends the same request with the same key:
 * the server replays the 201 instead of answering "email already registered". After a definite
 * refusal (a 4xx) nothing was created, so the key is replaced and the user can fix the form freely.
 */
export function SignUp() {
  const [idempotencyKey, setIdempotencyKey] = useState(newIdempotencyKey);
  const [uncertain, setUncertain] = useState(false);
  const [step, setStep] = useState(0);
  const [form, setForm] = useState<Form>({
    email: "",
    password: "",
    firstName: "",
    lastName: "",
    dateOfBirth: "",
  });
  const [errors, setErrors] = useState<Partial<Record<keyof Form, string>>>({});
  const [notice, setNotice] = useState<string>();
  const [busy, setBusy] = useState(false);

  const update = (field: keyof Form) => (event: { target: { value: string } }) => {
    if (uncertain) return; // locked: the retry must send exactly what was sent before
    setForm({ ...form, [field]: event.target.value });
    setErrors({ ...errors, [field]: undefined });
  };

  const stepErrors = (): Partial<Record<keyof Form, string>> => {
    const found: Partial<Record<keyof Form, string>> = {};
    if (step === 0) {
      if (!/^\S+@\S+\.\S+$/.test(form.email.trim())) found.email = "Enter a valid email";
      if (form.password.length < 8) found.password = "Use at least 8 characters";
    }
    if (step === 1) {
      if (!form.firstName.trim()) found.firstName = "Enter your first name";
      if (!form.lastName.trim()) found.lastName = "Enter your last name";
    }
    if (step === 2 && !form.dateOfBirth) found.dateOfBirth = "Enter your date of birth";
    return found;
  };

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setNotice(undefined);
    const found = stepErrors();
    if (Object.keys(found).length > 0) {
      setErrors(found);
      return;
    }
    if (step < STEPS.length - 1) {
      setStep(step + 1);
      return;
    }

    setBusy(true);
    try {
      await call(
        api.POST("/v1/users", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: form,
        }),
      );
      const login = await call(
        api.POST("/v1/sessions", { body: { email: form.email, password: form.password } }),
      );
      session.logIn(login.accessToken); // the app now shows "Checking your details"
    } catch (error) {
      if (isAmbiguous(error)) {
        setUncertain(true);
        setNotice(
          "We couldn't confirm your account was created. Try again: you won't get two accounts.",
        );
      } else {
        setUncertain(false);
        setIdempotencyKey(newIdempotencyKey()); // nothing was stored under the old key
        showError(error);
      }
    } finally {
      setBusy(false);
    }
  };

  const showError = (error: unknown) => {
    if (!(error instanceof ApiError)) return setNotice(messageFor(error));
    if (error.code === "IDEMPOTENCY_KEY_REUSED") {
      return setNotice("Your account may already exist. Log in instead.");
    }
    if (error.code === "EMAIL_ALREADY_REGISTERED") {
      setErrors({ email: messageFor(error) });
      return setStep(0);
    }
    const fieldErrors: Partial<Record<keyof Form, string>> = {};
    for (const field of Object.keys(STEP_OF) as (keyof Form)[]) {
      const message = error.fieldError(field);
      // Bean Validation messages read "must be ...": capitalise them into a sentence.
      if (message) fieldErrors[field] = message.charAt(0).toUpperCase() + message.slice(1);
    }
    const firstStep = Math.min(
      ...Object.keys(fieldErrors).map((field) => STEP_OF[field as keyof Form]),
    );
    if (Number.isFinite(firstStep)) {
      setErrors(fieldErrors);
      return setStep(firstStep);
    }
    setNotice(messageFor(error));
  };

  return (
    <Screen label="Sign up">
      <TopBar back={!uncertain} onBack={step > 0 ? () => setStep(step - 1) : undefined} />
      <form className={ui.stack} style={{ flex: 1 }} onSubmit={submit} noValidate>
        <p className={ui.hint}>
          Step {step + 1} of {STEPS.length}
        </p>
        <h1 className={ui.title}>{STEPS[step]}</h1>

        {step === 0 && (
          <>
            <Field
              label="Email"
              type="email"
              autoComplete="email"
              inputMode="email"
              placeholder="ana@example.com"
              value={form.email}
              onChange={update("email")}
              error={errors.email}
              autoFocus
            />
            <Field
              label="Password"
              type="password"
              autoComplete="new-password"
              value={form.password}
              onChange={update("password")}
              error={errors.password}
              hint="At least 8 characters"
            />
          </>
        )}
        {step === 1 && (
          <>
            <Field
              label="First name"
              autoComplete="given-name"
              value={form.firstName}
              onChange={update("firstName")}
              error={errors.firstName}
              autoFocus
            />
            <Field
              label="Last name"
              autoComplete="family-name"
              value={form.lastName}
              onChange={update("lastName")}
              error={errors.lastName}
            />
          </>
        )}
        {step === 2 && (
          <Field
            label="Date of birth"
            type="date"
            autoComplete="bday"
            value={form.dateOfBirth}
            onChange={update("dateOfBirth")}
            error={errors.dateOfBirth}
            hint="You need to be 18 or over"
            autoFocus
          />
        )}

        {notice && <Notice>{notice}</Notice>}
        <div className={ui.footer}>
          <Button type="submit" variant="primary" busy={busy}>
            {step < STEPS.length - 1
              ? "Continue"
              : busy
                ? "Creating your account…"
                : uncertain
                  ? "Try again"
                  : "Create account"}
          </Button>
        </div>
      </form>
    </Screen>
  );
}
