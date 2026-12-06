import { expect, type Page, test } from "@playwright/test";

/**
 * The N1 demo, end to end, against the real backend: sign up, get verified, top up, see the balance and
 * history, log out and back in. Run with SCREENSHOTS=1 to also save every screen to
 * docs/design/screenshots/n1/ (used in the pull request and the README).
 */
const PASSWORD = "correct horse battery";
const SHOTS = "../../docs/design/screenshots/n2";

async function shot(page: Page, name: string, dir = SHOTS) {
  if (!process.env.SCREENSHOTS) return;
  const theme = test.info().project.name;
  await page.waitForTimeout(700); // let sheets and count-ups settle
  await page.screenshot({ path: `${dir}/${name}-${theme}.png` });
}

async function signUp(page: Page, email: string, lastName: string) {
  await page.goto("/");
  await shot(page, "01-welcome");
  await page.getByRole("button", { name: "Open an account" }).click();

  await page.getByLabel("Email").fill(email);
  await page.getByLabel("Password").fill(PASSWORD);
  await shot(page, "02-signup");
  await page.getByRole("button", { name: "Continue" }).click();

  await page.getByLabel("First name").fill("Ana");
  await page.getByLabel("Last name").fill(lastName);
  await page.getByRole("button", { name: "Continue" }).click();

  await page.getByLabel("Date of birth").fill("1990-05-17");
  await page.getByRole("button", { name: "Create account" }).click();
}

test("sign up, get verified, top up, see balance and history", async ({ page }) => {
  const email = `e2e-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
  await signUp(page, email, "Silva");

  await expect(page.getByRole("heading", { name: "Checking your details" })).toBeVisible();
  await shot(page, "03-verifying");

  // The mocked identity check approves within seconds; the app moves on by itself.
  await expect(page.getByText("Recent activity")).toBeVisible({ timeout: 30_000 });
  await expect(page.getByRole("region", { name: "Balance" })).toContainText("€0.00");
  await shot(page, "04-home-empty");

  // Add a debit card and top up €50 from it with a preset (N2: the card is charged, then the money lands).
  await page.getByRole("link", { name: "Add money" }).first().click();
  await page.getByRole("button", { name: "Add a debit card" }).click();
  await page.getByLabel("Card number").fill("4242 4242 4242 4242");
  await page.getByLabel("Expiry").fill("12/30");
  await page.getByLabel("Security code").fill("123");
  await page.getByRole("button", { name: "Add card" }).click();
  await page.getByRole("button", { name: "€50" }).click();
  await shot(page, "05-add-money");
  await page.getByRole("button", { name: "Add €50.00" }).click();
  await expect(page.getByText("€50.00 added")).toBeVisible({ timeout: 15_000 });
  await shot(page, "06-added");
  await page.getByRole("button", { name: "Done" }).click();

  // And a custom amount with a comma, as many Europeans type it, from the card now on file.
  await page.getByRole("link", { name: "Add", exact: true }).click();
  await page.getByRole("button", { name: /Visa ••4242/ }).click();
  await page.getByLabel("Amount").fill("12,34");
  await page.getByRole("button", { name: "Add €12.34" }).click();
  await expect(page.getByText("€12.34 added")).toBeVisible({ timeout: 15_000 });
  await page.getByRole("button", { name: "Done" }).click();

  await expect(page.getByRole("region", { name: "Balance" })).toContainText("€62.34");
  await expect(page.getByText("+€50.00")).toBeVisible();
  await expect(page.getByText("+€12.34")).toBeVisible();
  await shot(page, "07-home");

  await page.getByRole("link", { name: "Details" }).click();
  await expect(page.getByText(/^PT\d{2} 8888 0001/)).toBeVisible();
  await shot(page, "08-account-details");
  await page.getByRole("button", { name: "Back" }).click();

  await page.getByRole("link", { name: "Your profile" }).click();
  await expect(page.getByText(email)).toBeVisible();
  await shot(page, "09-profile");
  await page.getByRole("button", { name: "Log out" }).click();
  await expect(page.getByRole("button", { name: "Open an account" })).toBeVisible();

  // Logging back in shows the same money: it lives in the ledger, not in the browser.
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByLabel("Email").fill(email);
  await page.getByLabel("Password").fill(PASSWORD);
  await shot(page, "10-login");
  await page.getByRole("button", { name: "Log in" }).click();
  await expect(page.getByRole("region", { name: "Balance" })).toContainText("€62.34");
});

test("N3: issue a card, reveal it, freeze it, set limits and block a category", async ({
  page,
}) => {
  const N3 = "../../docs/design/screenshots/n3";
  const email = `e2e-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
  await signUp(page, email, "Costa");
  await expect(page.getByText("Recent activity")).toBeVisible({ timeout: 30_000 });

  await page.getByRole("link", { name: "Cards" }).click();
  await expect(page.getByText("No cards yet")).toBeVisible();
  await page.getByRole("button", { name: "New card" }).click();
  await page.getByLabel("Name").fill("Online shopping");
  await page.getByRole("button", { name: "Create card" }).click();

  // The new card opens: reveal its details.
  await expect(page.getByRole("button", { name: "Show details" })).toBeVisible();
  await shot(page, "01-card", N3);
  await page.getByRole("button", { name: "Show details" }).click();
  await expect(page.getByText(/^4895 37\d{2} \d{4} \d{4}$/)).toBeVisible();
  await shot(page, "02-revealed", N3);
  await page.getByRole("button", { name: "Hide details" }).click();

  await page.getByRole("button", { name: "Freeze card" }).click();
  await expect(page.getByRole("button", { name: "Unfreeze card" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Show details" })).toBeDisabled();

  await page.getByLabel("Per payment (€)").fill("250");
  await page.getByRole("button", { name: "Save limits" }).click();
  await expect(page.getByText("Now €250.00 per payment")).toBeVisible();
  await page.getByRole("button", { name: "Gambling" }).click();
  await expect(page.getByRole("button", { name: "Gambling" })).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await shot(page, "03-frozen-settings", N3);

  await page.getByRole("button", { name: "Back" }).click();
  await expect(page.getByText("Frozen")).toBeVisible();
  await shot(page, "04-cards", N3);
});

test("N4: a card payment shows as Pending within a second, then Released after a reversal", async ({
  page,
  request,
}) => {
  const N4 = "../../docs/design/screenshots/n4";
  const email = `e2e-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
  await signUp(page, email, "Rocha");
  await expect(page.getByText("Recent activity")).toBeVisible({ timeout: 30_000 });

  // Money to spend: €50 from a debit card.
  await page.getByRole("link", { name: "Add money" }).first().click();
  await page.getByRole("button", { name: "Add a debit card" }).click();
  await page.getByLabel("Card number").fill("4242 4242 4242 4242");
  await page.getByLabel("Expiry").fill("12/30");
  await page.getByLabel("Security code").fill("123");
  await page.getByRole("button", { name: "Add card" }).click();
  await page.getByRole("button", { name: "€50" }).click();
  await page.getByRole("button", { name: "Add €50.00" }).click();
  await expect(page.getByText("€50.00 added")).toBeVisible({ timeout: 15_000 });
  await page.getByRole("button", { name: "Done" }).click();

  // A card, and its number (as a merchant's terminal would read it).
  await page.getByRole("link", { name: "Cards" }).click();
  await page.getByRole("button", { name: "New card" }).click();
  await page.getByLabel("Name").fill("Everyday");
  await page.getByRole("button", { name: "Create card" }).click();
  await page.getByRole("button", { name: "Show details" }).click();
  const number = (await page.getByText(/^4895 /).textContent())?.replaceAll(" ", "") ?? "";
  const expiry = (await page.getByText(/^\d{2}\/\d{2}$/).textContent()) ?? "";
  await page.getByRole("button", { name: "Back" }).click();
  await page.getByRole("button", { name: "Back" }).click();
  await expect(page.getByText("Recent activity")).toBeVisible();

  // The stub network authorizes €3.50 at a café (what C2 will do for real).
  const messageId = `e2e-${Date.now()}`;
  const send = (path: string, data: object) =>
    request.post(`http://localhost:8080/network/v1/${path}`, {
      headers: { Authorization: "Bearer dev-network-key-change-me" },
      data,
    });
  const answer = await send("authorizations", {
    messageId,
    stan: "000123",
    rrn: "E2E000000123",
    acquirerId: "stub-acquirer",
    pan: number,
    expMonth: Number(expiry.slice(0, 2)),
    expYear: 2000 + Number(expiry.slice(3)),
    amount: { amountMinor: 350, currency: "EUR" },
    entryMode: "CONTACTLESS",
    merchant: { name: "Coffee Corner", mcc: "5814", city: "Lisboa", country: "PT" },
    transmittedAt: new Date().toISOString(),
  });
  expect((await answer.json()).responseCode).toBe("00");

  // Home refreshes by itself: no reload.
  await expect(page.getByText("Coffee Corner")).toBeVisible({ timeout: 2_500 });
  await expect(page.getByText("Pending")).toBeVisible();
  await expect(page.getByRole("region", { name: "Balance" })).toContainText("€46.50");
  await shot(page, "01-pending", N4);

  // The network lost the reply and reverses: the hold is released.
  await send("reversals", {
    messageId: `rev-${messageId}`,
    originalMessageId: messageId,
    reason: "TIMEOUT",
    transmittedAt: new Date().toISOString(),
  });
  await expect(page.getByText("Released: Coffee Corner")).toBeVisible({ timeout: 2_500 });
  await expect(page.getByRole("region", { name: "Balance" })).toContainText("€50.00");
  await shot(page, "02-released", N4);
});

test("a user the identity check rejects is told so", async ({ page }) => {
  const email = `e2e-reject-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.com`;
  await signUp(page, email, "Reject"); // the demo last name the mocked check always rejects

  await expect(page.getByRole("heading", { name: "We couldn't verify you" })).toBeVisible({
    timeout: 30_000,
  });
  await shot(page, "11-rejected");
});

test("a wrong password gets a plain answer", async ({ page }) => {
  await page.goto("/login");
  await page.getByLabel("Email").fill("nobody@example.com");
  await page.getByLabel("Password").fill("wrong password");
  await page.getByRole("button", { name: "Log in" }).click();

  await expect(page.getByText("That email and password don't match. Try again.")).toBeVisible();
});
