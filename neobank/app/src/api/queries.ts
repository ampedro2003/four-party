import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { Money } from "../money/money";
import { api, call, type DisputeReason, newIdempotencyKey, type UpdateCard } from "./client";

export const keys = {
  me: ["me"] as const,
  accounts: ["accounts"] as const,
  transactions: (accountId: string) => ["transactions", accountId] as const,
  fundingCards: ["funding-cards"] as const,
  bankAccounts: ["bank-accounts"] as const,
  operation: (id: string) => ["operation", id] as const,
  cards: ["cards"] as const,
  disputes: ["disputes"] as const,
  dispute: (id: string) => ["dispute", id] as const,
  fxRates: ["fx-rates"] as const,
  assets: ["assets"] as const,
  holdings: ["holdings"] as const,
};

/** Operations that are still moving: the screen keeps asking until they settle (N2 design, polling). */
export function isSettled(status: string): boolean {
  return status === "COMPLETED" || status === "FAILED" || status === "RETURNED";
}

export function useMe(options: { pollWhilePending?: boolean } = {}) {
  return useQuery({
    queryKey: keys.me,
    queryFn: () => call(api.GET("/v1/users/me")),
    // The verifying screen polls until the identity check decides (N1-app design, "Verifying").
    refetchInterval: (query) =>
      options.pollWhilePending && query.state.data?.status === "PENDING_VERIFICATION"
        ? 2000
        : false,
  });
}

/**
 * How often Home refreshes balance and activity, so a card payment shows up as "Pending" within a
 * second (N4 design). React Query stops while the page is in the background.
 */
export const LIVE_MS = 1000;

export function useAccounts(options: { live?: boolean } = {}) {
  return useQuery({
    queryKey: keys.accounts,
    queryFn: () => call(api.GET("/v1/accounts")),
    refetchInterval: options.live ? LIVE_MS : false,
  });
}

export function useTransactions(accountId: string | undefined, options: { live?: boolean } = {}) {
  return useQuery({
    refetchInterval: options.live ? LIVE_MS : false,
    queryKey: keys.transactions(accountId ?? "none"),
    queryFn: () =>
      call(
        api.GET("/v1/accounts/{accountId}/transactions", {
          params: { path: { accountId: accountId ?? "" }, query: { limit: 50 } },
        }),
      ),
    enabled: accountId !== undefined,
  });
}

/**
 * Adds money. The caller owns the Idempotency-Key: one per attempt, reused on retries, so a retry after
 * a timeout can never add the money twice.
 */
export function useTopUp(accountId: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ amount, idempotencyKey }: { amount: Money; idempotencyKey: string }) =>
      call(
        api.POST("/v1/accounts/{accountId}/top-ups", {
          params: { path: { accountId }, header: { "Idempotency-Key": idempotencyKey } },
          body: { amount },
        }),
      ),
    // After EVERY attempt, success or not: if the answer was lost, the money may have arrived anyway,
    // and the screen must show what the server actually has.
    onSettled: async () => {
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: keys.accounts }),
        queryClient.invalidateQueries({ queryKey: keys.transactions(accountId) }),
      ]);
    },
  });
}

export function useFundingCards() {
  return useQuery({
    queryKey: keys.fundingCards,
    queryFn: () => call(api.GET("/v1/funding-cards")),
  });
}

export function useBankAccounts() {
  return useQuery({
    queryKey: keys.bankAccounts,
    queryFn: () => call(api.GET("/v1/bank-accounts")),
  });
}

/**
 * Follows an operation until it settles: every second while PENDING or SUBMITTED, then stops. When it
 * settles, the balance and history are reloaded, because that is when money moved.
 */
export function useOperation(id: string | undefined, accountId: string) {
  const queryClient = useQueryClient();
  return useQuery({
    queryKey: keys.operation(id ?? "none"),
    queryFn: async () => {
      const operation = await call(
        api.GET("/v1/operations/{operationId}", { params: { path: { operationId: id ?? "" } } }),
      );
      if (isSettled(operation.status)) {
        await Promise.all([
          queryClient.invalidateQueries({ queryKey: keys.accounts }),
          queryClient.invalidateQueries({ queryKey: keys.transactions(accountId) }),
        ]);
      }
      return operation;
    },
    enabled: id !== undefined,
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return status && isSettled(status) ? false : 1000;
    },
  });
}

/** Reloads what any money movement may have changed, after every attempt (success or not). */
function useRefreshMoney(accountId: string) {
  const queryClient = useQueryClient();
  return async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: keys.accounts }),
      queryClient.invalidateQueries({ queryKey: keys.transactions(accountId) }),
    ]);
  };
}

export function useLookUpUser() {
  return useMutation({
    mutationFn: (email: string) =>
      call(api.GET("/v1/users/lookup", { params: { query: { email } } })),
  });
}

export type TransferInput = {
  toUserId: string;
  amount: Money;
  note?: string;
  idempotencyKey: string;
};

export function useTransfer(accountId: string) {
  const refresh = useRefreshMoney(accountId);
  return useMutation({
    mutationFn: ({ toUserId, amount, note, idempotencyKey }: TransferInput) =>
      call(
        api.POST("/v1/transfers", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { fromAccountId: accountId, toUserId, amount, note: note || undefined },
        }),
      ),
    onSettled: refresh,
  });
}

export function useCardTopUp(accountId: string) {
  return useMutation({
    mutationFn: ({
      fundingCardId,
      amount,
      idempotencyKey,
    }: {
      fundingCardId: string;
      amount: Money;
      idempotencyKey: string;
    }) =>
      call(
        api.POST("/v1/accounts/{accountId}/card-top-ups", {
          params: { path: { accountId }, header: { "Idempotency-Key": idempotencyKey } },
          body: { fundingCardId, amount },
        }),
      ),
  });
}

export function useWithdraw(accountId: string) {
  const refresh = useRefreshMoney(accountId);
  return useMutation({
    mutationFn: ({
      bankAccountId,
      amount,
      idempotencyKey,
    }: {
      bankAccountId: string;
      amount: Money;
      idempotencyKey: string;
    }) =>
      call(
        api.POST("/v1/accounts/{accountId}/withdrawals", {
          params: { path: { accountId }, header: { "Idempotency-Key": idempotencyKey } },
          body: { bankAccountId, amount },
        }),
      ),
    // The money leaves the balance at once (into "in transit"), so the balance must reload now.
    onSettled: refresh,
  });
}

export type CardInput = { number: string; expMonth: number; expYear: number; cvv: string };

export function useLinkCard() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ card, idempotencyKey }: { card: CardInput; idempotencyKey: string }) =>
      call(
        api.POST("/v1/funding-cards", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: card,
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.fundingCards }),
  });
}

export function useLinkBankAccount() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      iban,
      holderName,
      idempotencyKey,
    }: {
      iban: string;
      holderName: string;
      idempotencyKey: string;
    }) =>
      call(
        api.POST("/v1/bank-accounts", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { iban, holderName },
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.bankAccounts }),
  });
}

export function useRemoveFundingCard() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (id: string) =>
      call(
        api.DELETE("/v1/funding-cards/{fundingCardId}", {
          params: { path: { fundingCardId: id } },
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.fundingCards }),
  });
}

export function useRemoveBankAccount() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (id: string) =>
      call(
        api.DELETE("/v1/bank-accounts/{bankAccountId}", {
          params: { path: { bankAccountId: id } },
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.bankAccounts }),
  });
}

/** Issued cards (N3): active and frozen; cancelled ones aren't listed. */
export function useCards() {
  return useQuery({
    queryKey: keys.cards,
    queryFn: () => call(api.GET("/v1/cards")),
  });
}

export function useIssueCard() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ name, idempotencyKey }: { name: string; idempotencyKey: string }) =>
      call(
        api.POST("/v1/cards", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { name },
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.cards }),
  });
}

/** Sets values (status, name, limits, categories): repeating it is harmless, so it needs no key. */
export function useUpdateCard(id: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (body: UpdateCard) =>
      call(api.PATCH("/v1/cards/{cardId}", { params: { path: { cardId: id } }, body })),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.cards }),
  });
}

export function useCancelCard(id: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: () => call(api.DELETE("/v1/cards/{cardId}", { params: { path: { cardId: id } } })),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.cards }),
  });
}

/**
 * The full number and security code. A mutation, not a query, on purpose: nothing is cached, and the
 * screen drops the answer after 30 seconds (ADR 0018, N3 design).
 */
export function useRevealCard(id: string) {
  return useMutation({
    mutationFn: () =>
      call(api.GET("/v1/cards/{cardId}/details", { params: { path: { cardId: id } } })),
  });
}

/** Disputes still moving (being filed, or waiting on the merchant or the network) are polled. */
export function isDisputeSettled(status: string): boolean {
  return status === "REJECTED" || status === "CLOSED";
}

const DISPUTE_POLL_MS = 2000;

export function useDisputes() {
  return useQuery({
    queryKey: keys.disputes,
    queryFn: () => call(api.GET("/v1/disputes")),
  });
}

export function useDispute(id: string) {
  return useQuery({
    queryKey: keys.dispute(id),
    queryFn: () =>
      call(api.GET("/v1/disputes/{disputeId}", { params: { path: { disputeId: id } } })),
    refetchInterval: (query) => {
      const status = query.state.data?.status;
      return status && isDisputeSettled(status) ? false : DISPUTE_POLL_MS;
    },
  });
}

/**
 * Disputes a card payment. The answer is 202 SUBMITTING: the card network hears of it a moment later,
 * and the money comes back once it's OPEN (N6 design). One key per attempt, reused on retries.
 */
export function useCreateDispute() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      transactionId,
      reasonCode,
      note,
      idempotencyKey,
    }: {
      transactionId: string;
      reasonCode: DisputeReason;
      note?: string;
      idempotencyKey: string;
    }) =>
      call(
        api.POST("/v1/disputes", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { transactionId, reasonCode, ...(note ? { note } : {}) },
        }),
      ),
    onSettled: () =>
      Promise.all([
        queryClient.invalidateQueries({ queryKey: keys.disputes }),
        queryClient.invalidateQueries({ queryKey: ["transactions"] }),
      ]),
  });
}

/** Accepting the merchant's evidence or escalating: both safe to repeat, the server answers as it is. */
export function useAnswerDispute(id: string) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      answer,
      idempotencyKey,
    }: {
      answer: "accept" | "escalate";
      idempotencyKey: string;
    }) => {
      const params = {
        path: { disputeId: id },
        header: { "Idempotency-Key": idempotencyKey },
      };
      return call(
        answer === "accept"
          ? api.POST("/v1/disputes/{disputeId}/acceptance", { params })
          : api.POST("/v1/disputes/{disputeId}/escalation", { params }),
      );
    },
    onSettled: () =>
      Promise.all([
        queryClient.invalidateQueries({ queryKey: keys.dispute(id) }),
        queryClient.invalidateQueries({ queryKey: keys.disputes }),
        queryClient.invalidateQueries({ queryKey: ["transactions"] }),
        queryClient.invalidateQueries({ queryKey: keys.accounts }),
      ]),
  });
}

/** Mid rates against the euro, for display; refreshed every 10 s while shown (N7). */
export function useFxRates() {
  return useQuery({
    queryKey: keys.fxRates,
    queryFn: () => call(api.GET("/v1/fx-rates")),
    refetchInterval: 10_000,
  });
}

export function useOpenAccount() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ currency, idempotencyKey }: { currency: string; idempotencyKey: string }) =>
      call(
        api.POST("/v1/accounts", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { currency },
        }),
      ),
    onSettled: () => queryClient.invalidateQueries({ queryKey: keys.accounts }),
  });
}

/** A price to act on: it moves nothing, so each ask may use a fresh key (the server doesn't keep it). */
export function useFxQuote() {
  return useMutation({
    mutationFn: (body: { fromAccountId: string; toAccountId: string; sellAmountMinor: number }) =>
      call(
        api.POST("/v1/fx-quotes", {
          params: { header: { "Idempotency-Key": newIdempotencyKey() } },
          body,
        }),
      ),
  });
}

/** Exchanges a quote; the caller owns the key (useAttempt), so a retry never exchanges twice. */
export function useExchange() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ quoteId, idempotencyKey }: { quoteId: string; idempotencyKey: string }) =>
      call(
        api.POST("/v1/fx-exchanges", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { quoteId },
        }),
      ),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: keys.accounts });
      queryClient.invalidateQueries({ queryKey: ["transactions"] });
    },
  });
}

/** The main account (EUR, with the IBAN and the cards), whatever other currencies are open (N7). */
export function mainAccount<A extends { currency: string }>(
  accounts: A[] | undefined,
): A | undefined {
  return accounts?.find((a) => a.currency === "EUR") ?? accounts?.[0];
}

/** Asset prices for display, refreshed every 10 s while shown (N8). */
export function useAssets() {
  return useQuery({
    queryKey: keys.assets,
    queryFn: () => call(api.GET("/v1/assets")),
    refetchInterval: 10_000,
  });
}

export function useHoldings() {
  return useQuery({
    queryKey: keys.holdings,
    queryFn: () => call(api.GET("/v1/holdings")),
    refetchInterval: 10_000,
  });
}

/** A price for a trade: it moves nothing, so each ask may use a fresh key (the server doesn't keep it). */
export function useInvestmentQuote() {
  return useMutation({
    mutationFn: (body: {
      asset: string;
      side: "BUY" | "SELL";
      amountMinor?: number;
      quantity?: string;
    }) =>
      call(
        api.POST("/v1/investment-quotes", {
          params: { header: { "Idempotency-Key": newIdempotencyKey() } },
          body,
        }),
      ),
  });
}

/** Executes a quote; the caller owns the key (useAttempt), so a retry never trades twice. */
export function useInvestmentOrder() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ quoteId, idempotencyKey }: { quoteId: string; idempotencyKey: string }) =>
      call(
        api.POST("/v1/investment-orders", {
          params: { header: { "Idempotency-Key": idempotencyKey } },
          body: { quoteId },
        }),
      ),
    onSettled: () => {
      queryClient.invalidateQueries({ queryKey: keys.accounts });
      queryClient.invalidateQueries({ queryKey: keys.holdings });
      queryClient.invalidateQueries({ queryKey: ["transactions"] });
    },
  });
}
