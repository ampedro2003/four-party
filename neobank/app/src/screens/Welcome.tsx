import { useNavigate } from "react-router";
import { Button, Logo, Screen, ui } from "../ui/components";

export function Welcome() {
  const navigate = useNavigate();
  return (
    <Screen label="Welcome">
      <div className={ui.grow} />
      <div className={ui.stack} style={{ alignItems: "center", textAlign: "center" }}>
        <Logo large />
        <p className={ui.lead}>Your money, in one calm place.</p>
      </div>
      <div className={ui.grow} />
      <div className={ui.footer}>
        <Button variant="primary" onClick={() => navigate("/signup")}>
          Open an account
        </Button>
        <Button variant="ghost" onClick={() => navigate("/login")}>
          Log in
        </Button>
      </div>
    </Screen>
  );
}
