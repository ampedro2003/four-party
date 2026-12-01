import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { Money } from "../money/money";
import { api, call } from "./client";

export const keys = {
  me: ["me"] as const,
  accounts: ["accounts"] as const,
  transactions: (accountId: string) => ["transactions", accountId] as const,
};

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

export function useAccounts() {
  return useQuery({
    queryKey: keys.accounts,
    queryFn: () => call(api.GET("/v1/accounts")),
  });
}

export function useTransactions(accountId: string | undefined) {
  return useQuery({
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
