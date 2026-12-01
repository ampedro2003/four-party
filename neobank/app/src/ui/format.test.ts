import { describe, expect, it } from "vitest";
import type { Transaction } from "../api/client";
import { groupIban } from "../screens/AccountDetails";
import { dayLabel, groupByDay } from "./Activity";

describe("dayLabel", () => {
  const now = new Date(2026, 11, 1, 15, 0); // 1 Dec 2026, local time

  it("says Today and Yesterday", () => {
    expect(dayLabel(new Date(2026, 11, 1, 0, 5).toISOString(), now)).toBe("Today");
    expect(dayLabel(new Date(2026, 10, 30, 23, 59).toISOString(), now)).toBe("Yesterday");
  });

  it("names older days, with the year only when it differs", () => {
    expect(dayLabel(new Date(2026, 10, 28, 12).toISOString(), now)).toBe("Sat 28 Nov");
    expect(dayLabel(new Date(2025, 10, 28, 12).toISOString(), now)).toBe("Fri, 28 Nov 2025");
  });
});

describe("groupByDay", () => {
  it("keeps the API's newest-first order inside consecutive day groups", () => {
    const at = (day: number, hour: number) =>
      ({
        id: `${day}-${hour}`,
        createdAt: new Date(2026, 11, day, hour).toISOString(),
      }) as Transaction;
    const yesterday = {
      id: "30-18",
      createdAt: new Date(2026, 10, 30, 18).toISOString(),
    } as Transaction;
    const groups = groupByDay([at(1, 14), at(1, 9), yesterday], new Date(2026, 11, 1, 15));

    expect(groups.map((g) => g.label)).toEqual(["Today", "Yesterday"]);
    expect(groups[0]?.items.map((t) => t.id)).toEqual(["1-14", "1-9"]);
  });
});

describe("groupIban", () => {
  it("groups in fours for reading", () => {
    expect(groupIban("PT50000201231234567890154")).toBe("PT50 0002 0123 1234 5678 9015 4");
  });
});
