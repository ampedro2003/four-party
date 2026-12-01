import { Navigate, Route, Routes } from "react-router";
import { ApiError } from "./api/client";
import { useMe } from "./api/queries";
import { AccountDetails } from "./screens/AccountDetails";
import { Home } from "./screens/Home";
import { LogIn } from "./screens/LogIn";
import { Profile } from "./screens/Profile";
import { SignUp } from "./screens/SignUp";
import { Rejected, Verifying } from "./screens/Verifying";
import { Welcome } from "./screens/Welcome";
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
          <Route path="/profile" element={<Profile user={user} />} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      );
  }
}
