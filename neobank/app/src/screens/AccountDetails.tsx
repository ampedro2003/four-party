import { useState } from "react";
import type { User } from "../api/client";
import { mainAccount, useAccounts } from "../api/queries";
import { Icon, Screen, Skeleton, TopBar, ui } from "../ui/components";

/** "PT50888800010000000000190" → "PT50 8888 0001 0000 0000 0019 0" */
export function groupIban(iban: string): string {
  return iban.replace(/(.{4})(?!$)/g, "$1 ");
}

const opened = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "long", year: "numeric" });

export function AccountDetails({ user }: { user: User }) {
  const main = mainAccount(useAccounts().data?.data);
  return (
    <Screen label="Account details">
      <TopBar title="Account details" />
      {!main ? (
        <Skeleton width="100%" height="220px" />
      ) : (
        <>
          <p className={ui.lead}>
            Share these details to receive bank transfers into your main {main.currency} account.
          </p>
          <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
            <DetailRow label="Account holder" value={`${user.firstName} ${user.lastName}`} />
            {main.iban && (
              <DetailRow label="IBAN" value={groupIban(main.iban)} copyValue={main.iban} />
            )}
            <DetailRow label="Currency" value={main.currency} />
            <DetailRow label="Status" value={main.status === "ACTIVE" ? "Active" : main.status} />
            <DetailRow label="Opened" value={opened.format(new Date(main.createdAt))} />
          </ul>
        </>
      )}
    </Screen>
  );
}

function DetailRow({
  label,
  value,
  copyValue,
}: {
  label: string;
  value: string;
  copyValue?: string;
}) {
  const [copied, setCopied] = useState(false);
  return (
    <li className={ui.row}>
      <span className={ui.rowMain}>
        <span className={ui.rowSub}>{label}</span>
        <span className={ui.detailValue}>{value}</span>
      </span>
      {copyValue && (
        <button
          type="button"
          className={ui.iconButton}
          aria-label={copied ? `${label} copied` : `Copy ${label}`}
          onClick={async () => {
            await navigator.clipboard?.writeText(copyValue);
            setCopied(true);
            setTimeout(() => setCopied(false), 1500);
          }}
        >
          <Icon name={copied ? "check" : "copy"} size={20} />
        </button>
      )}
    </li>
  );
}
