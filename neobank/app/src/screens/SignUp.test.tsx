import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import { session } from "../session/session";
import { SignUp } from "./SignUp";

const USER = {
  id: "usr_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  email: "ana@example.com",
  firstName: "Ana",
  lastName: "Silva",
  dateOfBirth: "1990-05-17",
  status: "PENDING_VERIFICATION",
  createdAt: "2026-12-01T10:00:00.000Z",
};

/** Answers POST /v1/users and POST /v1/sessions from queues; records the signup keys. */
function fakeApi(signups: (Response | "network-error")[]) {
  const keys: (string | null)[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      const path = new URL(request.url).pathname;
      if (path === "/v1/users") {
        keys.push(request.headers.get("Idempotency-Key"));
        const answer = signups.shift();
        if (!answer || answer === "network-error") throw new TypeError("Failed to fetch");
        return answer;
      }
      return Response.json({
        accessToken: "token",
        tokenType: "Bearer",
        expiresAt: "2026-12-02T10:00:00.000Z",
      });
    }),
  );
  return { keys };
}

async function fillAllSteps() {
  render(
    <MemoryRouter>
      <SignUp />
    </MemoryRouter>,
  );
  await userEvent.type(screen.getByLabelText("Email"), "ana@example.com");
  await userEvent.type(screen.getByLabelText("Password"), "correct horse battery");
  await userEvent.click(screen.getByRole("button", { name: "Continue" }));
  await userEvent.type(screen.getByLabelText("First name"), "Ana");
  await userEvent.type(screen.getByLabelText("Last name"), "Silva");
  await userEvent.click(screen.getByRole("button", { name: "Continue" }));
  await userEvent.type(screen.getByLabelText("Date of birth"), "1990-05-17");
  await userEvent.click(screen.getByRole("button", { name: "Create account" }));
}

describe("SignUp", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    session.logOut();
  });

  it("after a lost answer, locks the form and retries with the same key (no second account)", async () => {
    const { keys } = fakeApi(["network-error", Response.json(USER, { status: 201 })]);
    await fillAllSteps();

    expect(await screen.findByText(/couldn't confirm your account was created/)).toBeVisible();
    expect(screen.queryByRole("button", { name: "Back" })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));

    await vi.waitFor(() => expect(session.token()).toBe("token"));
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it("takes a field error from the API back to the step that has the field", async () => {
    fakeApi([
      Response.json(
        {
          type: "about:blank",
          title: "Validation failed",
          status: 400,
          code: "VALIDATION_FAILED",
          errors: [{ field: "email", message: "must be a well-formed email address" }],
        },
        { status: 400, headers: { "Content-Type": "application/problem+json" } },
      ),
    ]);
    await fillAllSteps();

    expect(await screen.findByText("Must be a well-formed email address")).toBeVisible();
    expect(screen.getByText("Step 1 of 3")).toBeVisible();
  });
});
