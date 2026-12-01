import { useEffect, useRef, useState } from "react";
import { type Money, moneyParts } from "../money/money";
import s from "./ui.module.css";

/** An amount in a list or a button: tabular figures, optional sign and colour for money in. */
export function Amount({ money, signed }: { money: Money; signed?: "in" | "out" }) {
  const { whole, fraction } = moneyParts(money);
  const sign = signed === "in" ? "+" : signed === "out" ? "−" : "";
  return (
    <span className={[s.amount, signed === "in" ? s.positive : ""].join(" ")}>
      {sign}
      {whole}
      {fraction}
    </span>
  );
}

/**
 * The big balance, with the cents smaller. When the balance changes it counts up (or down) to the new
 * value over ~0.6 s; the animation works on integer minor units only, and is skipped when the user
 * prefers reduced motion. Screen readers get the final value straight away.
 */
export function Balance({ money }: { money: Money }) {
  const shown = useCountUp(money.amountMinor);
  const { whole, fraction } = moneyParts({ ...money, amountMinor: shown });
  const final = moneyParts(money);
  return (
    <p className={[s.amount, s.balance].join(" ")}>
      <span aria-hidden="true">
        {whole}
        <span className={s.cents}>{fraction}</span>
      </span>
      <span className="sr-only">{final.whole + final.fraction}</span>
    </p>
  );
}

function useCountUp(target: number): number {
  const [value, setValue] = useState(target);
  const from = useRef(target);

  useEffect(() => {
    const start = from.current;
    from.current = target;
    const reduced = window.matchMedia?.("(prefers-reduced-motion: reduce)").matches;
    if (start === target || reduced) {
      setValue(target);
      return;
    }
    const duration = 600;
    const began = performance.now();
    let frame = 0;
    const step = (now: number) => {
      const t = Math.min(1, (now - began) / duration);
      const eased = 1 - (1 - t) ** 3;
      setValue(Math.round(start + (target - start) * eased)); // stays an integer
      if (t < 1) frame = requestAnimationFrame(step);
    };
    frame = requestAnimationFrame(step);
    return () => cancelAnimationFrame(frame);
  }, [target]);

  return value;
}
