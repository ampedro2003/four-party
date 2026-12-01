import * as Dialog from "@radix-ui/react-dialog";
import { type ButtonHTMLAttributes, type InputHTMLAttributes, type ReactNode, useId } from "react";
import { useNavigate } from "react-router";
import s from "./ui.module.css";

/** One phone-width column; every screen sits in one. */
export function Screen({ children, label }: { children: ReactNode; label: string }) {
  return (
    <main className={s.screen} aria-label={label}>
      {children}
    </main>
  );
}

export function TopBar({
  title,
  back = true,
  onBack,
}: {
  title?: string;
  back?: boolean;
  /** Overrides "go back in history", for screens with steps of their own. */
  onBack?: () => void;
}) {
  const navigate = useNavigate();
  return (
    <header className={s.topBar}>
      {back && (
        <button
          type="button"
          className={s.iconButton}
          aria-label="Back"
          onClick={() => (onBack ? onBack() : navigate(-1))}
        >
          <Icon name="back" />
        </button>
      )}
      {title && <h1 className={s.topBarTitle}>{title}</h1>}
    </header>
  );
}

type ButtonProps = ButtonHTMLAttributes<HTMLButtonElement> & {
  variant?: "primary" | "secondary" | "ghost";
  busy?: boolean;
  full?: boolean;
};

/** A button. While `busy`, it stays enabled-looking but ignores clicks, so double taps do nothing. */
export function Button({
  variant = "secondary",
  busy = false,
  full = true,
  className,
  onClick,
  type = "button",
  ...rest
}: ButtonProps) {
  return (
    <button
      type={type}
      className={[s.button, s[variant], full ? s.full : "", className ?? ""].join(" ")}
      aria-busy={busy}
      onClick={(event) => {
        if (busy) {
          event.preventDefault();
          return;
        }
        onClick?.(event);
      }}
      {...rest}
    />
  );
}

type FieldProps = InputHTMLAttributes<HTMLInputElement> & {
  label: string;
  error?: string;
  hint?: string;
};

export function Field({ label, error, hint, ...input }: FieldProps) {
  const id = useId();
  const messageId = `${id}-message`;
  return (
    <div className={s.field}>
      <label className={s.label} htmlFor={id}>
        {label}
      </label>
      <input
        id={id}
        className={s.input}
        aria-invalid={error ? true : undefined}
        aria-describedby={error || hint ? messageId : undefined}
        {...input}
      />
      {error ? (
        <p id={messageId} className={s.fieldError} role="alert">
          {error}
        </p>
      ) : hint ? (
        <p id={messageId} className={s.hint}>
          {hint}
        </p>
      ) : null}
    </div>
  );
}

export function Notice({ children }: { children: ReactNode }) {
  return (
    <p className={s.notice} role="alert">
      {children}
    </p>
  );
}

export function Logo({ large = false }: { large?: boolean }) {
  return (
    <span className={[s.logo, large ? s.logoLarge : ""].join(" ")}>
      <span className={s.logoMark} aria-hidden="true">
        C
      </span>
      Cais
    </span>
  );
}

export function Skeleton({ width, height }: { width: string; height: string }) {
  return <span className={s.skeleton} style={{ width, height }} aria-hidden="true" />;
}

/** A bottom sheet: Radix Dialog handles focus trapping, Escape and screen readers. */
export function Sheet({
  open,
  onOpenChange,
  title,
  children,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: string;
  children: ReactNode;
}) {
  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className={s.scrim} />
        <Dialog.Content className={s.sheet} aria-describedby={undefined}>
          <span className={s.sheetHandle} aria-hidden="true" />
          <Dialog.Title className={s.topBarTitle}>{title}</Dialog.Title>
          {children}
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}

const ICONS = {
  back: "M15 6l-6 6 6 6",
  plus: "M12 5v14M5 12h14",
  card: "M3 7h18v10H3zM3 11h18",
  check: "M5 12l5 5 9-10",
  copy: "M9 9h10v10H9zM5 15V5h10",
  arrowIn: "M12 5v14M6 13l6 6 6-6",
  user: "M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4 20c1.5-4 5-5 8-5s6.5 1 8 5",
  logOut: "M15 12H4M8 8l-4 4 4 4M13 4h6v16h-6",
} as const;

/** A small set of line icons, drawn inline so there's no icon font to load. */
export function Icon({ name, size = 22 }: { name: keyof typeof ICONS; size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={2}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d={ICONS[name]} />
    </svg>
  );
}

export { s as ui };
