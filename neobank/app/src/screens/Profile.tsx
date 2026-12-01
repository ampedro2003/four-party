import { useQueryClient } from "@tanstack/react-query";
import type { User } from "../api/client";
import { session } from "../session/session";
import { Button, Icon, Screen, TopBar, ui } from "../ui/components";
import { initials } from "./Home";
import h from "./home.module.css";

const since = new Intl.DateTimeFormat("en-GB", { month: "long", year: "numeric" });

export function Profile({ user }: { user: User }) {
  const queryClient = useQueryClient();
  return (
    <Screen label="Profile">
      <TopBar title="Profile" />
      <div className={ui.stack} style={{ alignItems: "center", textAlign: "center" }}>
        <span className={h.avatar} style={{ width: 72, height: 72, fontSize: "1.5rem" }}>
          {initials(user)}
        </span>
        <h2 className={ui.title}>
          {user.firstName} {user.lastName}
        </h2>
        <p className={ui.lead}>Customer since {since.format(new Date(user.createdAt))}</p>
      </div>
      <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
        <li className={ui.row}>
          <span className={ui.rowMain}>
            <span className={ui.rowSub}>Email</span>
            <span>{user.email}</span>
          </span>
        </li>
        <li className={ui.row}>
          <span className={ui.rowMain}>
            <span className={ui.rowSub}>Status</span>
            <span>{user.status === "ACTIVE" ? "Verified" : user.status}</span>
          </span>
        </li>
      </ul>
      <div className={ui.footer}>
        <Button
          onClick={() => {
            session.logOut();
            queryClient.clear(); // nothing of this user stays in memory
          }}
        >
          <Icon name="logOut" size={20} />
          Log out
        </Button>
      </div>
    </Screen>
  );
}
