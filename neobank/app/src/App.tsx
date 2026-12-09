import { Navigate, Route, Routes } from "react-router";
import type { Account, User } from "./api/client";
import { ApiError } from "./api/client";
import { mainAccount, useAccounts, useMe } from "./api/queries";
import { AccountDetails } from "./screens/AccountDetails";
import { AddMoney } from "./screens/AddMoney";
import { CardDetails, Cards } from "./screens/Cards";
import { Currencies } from "./screens/Currencies";
import { DisputeDetails, Disputes, NewDispute } from "./screens/Disputes";
import { Exchange } from "./screens/Exchange";
import { Home } from "./screens/Home";
import { Invest } from "./screens/Invest";
import { LogIn } from "./screens/LogIn";
import { Profile } from "./screens/Profile";
import { SendMoney } from "./screens/SendMoney";
import { SignUp } from "./screens/SignUp";
import { Trade } from "./screens/Trade";
import { Rejected, Verifying } from "./screens/Verifying";
import { Welcome } from "./screens/Welcome";
import { Withdraw } from "./screens/Withdraw";
import { useToken } from "./session/session";
import { Button, Notice, Screen, Skeleton, ui } from "./ui/components";

/**
 * Which screens exist depends on who is looking:
 * - no token: welcome, sign up, log in;
 * - a token: the user's status decides (verifying, rejected, or the app itself).
 */
export function App() {
  const token = useToken();
  return token ? <SignedIn /> : <SignedOut />;
}

function SignedOut() {
  return (
    <Routes>
      <Route path="/" element={<Welcome />} />
      <Route path="/signup" element={<SignUp />} />
      <Route path="/login" element={<LogIn />} />
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}

function SignedIn() {
  const me = useMe({ pollWhilePending: true });

  if (me.isError) {
    // A 401 already logged us out (client middleware); anything else is worth a retry.
    const network = me.error instanceof ApiError && me.error.code === "NETWORK";
    return (
      <Screen label="Something went wrong">
        <div className={ui.grow} />
        <Notice>
          {network ? "Couldn't reach Cais. Check your connection." : "Something went wrong."}
        </Notice>
        <Button variant="primary" onClick={() => me.refetch()}>
          Try again
        </Button>
      </Screen>
    );
  }
  if (!me.data) {
    return (
      <Screen label="Loading">
        <Skeleton width="40%" height="1.5rem" />
        <Skeleton width="100%" height="160px" />
      </Screen>
    );
  }

  const user = me.data;
  switch (user.status) {
    case "PENDING_VERIFICATION":
      return <Verifying />;
    case "REJECTED":
      return <Rejected />;
    default:
      return (
        <Routes>
          <Route path="/" element={<Home user={user} />} />
          <Route path="/account" element={<AccountDetails user={user} />} />
          <Route path="/cards" element={<Cards />} />
          <Route path="/cards/:cardId" element={<CardDetails />} />
          <Route path="/disputes" element={<Disputes />} />
          <Route path="/currencies" element={<Currencies />} />
          <Route path="/exchange" element={<Exchange />} />
          <Route path="/invest" element={<Invest />} />
          <Route path="/invest/:code" element={<Trade />} />
          <Route path="/disputes/new/:transactionId" element={<NewDispute />} />
          <Route path="/disputes/:disputeId" element={<DisputeDetails />} />
          <Route path="/profile" element={<Profile user={user} />} />
          <Route
            path="/send"
            element={
              <WithMainAccount>{(account) => <SendMoney account={account} />}</WithMainAccount>
            }
          />
          <Route
            path="/add"
            element={
              <WithMainAccount>{(account) => <AddMoney account={account} />}</WithMainAccount>
            }
          />
          <Route
            path="/withdraw"
            element={
              <WithMainAccount>
                {(account) => <Withdraw account={account} user={user as User} />}
              </WithMainAccount>
            }
          />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      );
  }
}

/** The money screens work on the main account; they wait for it (a skeleton) instead of guessing. */
function WithMainAccount({ children }: { children: (account: Account) => React.ReactNode }) {
  const accounts = useAccounts();
  const main = mainAccount(accounts.data?.data);
  if (!main) {
    return (
      <Screen label="Loading">
        {accounts.isError ? (
          <Notice>Couldn't load your account. Try again.</Notice>
        ) : (
          <Skeleton width="100%" height="160px" />
        )}
      </Screen>
    );
  }
  return <>{children(main)}</>;
}
