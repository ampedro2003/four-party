#!/usr/bin/env python3
"""The M7 "full neobank" checklist (docs/milestones/M7-full-neobank.md), run against the Compose demo
after the earlier milestones' checks.

A Cais customer with €100 sends €10 to a friend (N2). They open a US dollar account, exchange €20 at a
quoted rate and back again (N7). They buy Bitcoin and gold and sell them again, and can't close while
they hold any (N8). Their card still pays in euros from the main account. Every amount is exactly what
was quoted, every retry is a replay, and the euro balance ends at exactly what the steps add up to.

    docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
    python tools/demo/m7_check.py

Env: the variables of m1_check.py. Standard library only. Exits non-zero on the first failed check.
"""

import sys
import uuid
from decimal import ROUND_DOWN, ROUND_UP, Decimal

from m1_check import NEOBANK, Customer, call, expect, open_session, pay


def get(customer, path):
    status, body, _ = call("GET", f"{NEOBANK}{path}", token=customer.token)
    expect(status == 200, f"GET {path}", status)
    return body


def post(customer, path, body, key=None):
    return call("POST", f"{NEOBANK}{path}", body, customer.token, key or str(uuid.uuid4()))


def balance_of(customer, account_id):
    return get(customer, f"/v1/accounts/{account_id}")["balance"]["amountMinor"]


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ana = Customer()
    eur = ana.account
    expected = ana.balance()

    print("1. Money in and out: €10 to a friend")
    friend = Customer()
    found = get(ana, f"/v1/users/lookup?email={friend.email}")
    key = str(uuid.uuid4())
    status, sent, _ = post(ana, "/v1/transfers", {"fromAccountId": eur, "toUserId": found["id"],
                                                  "amount": {"amountMinor": 1_000, "currency": "EUR"}}, key)
    expect(status == 201, "the transfer goes through", sent)
    status, again, _ = post(ana, "/v1/transfers", {"fromAccountId": eur, "toUserId": found["id"],
                                                   "amount": {"amountMinor": 1_000, "currency": "EUR"}}, key)
    expect(again["id"] == sent["id"], "a retry is a replay", again)
    expected -= 1_000
    expect(ana.balance() == expected and friend.balance() == 11_000, "€10 moved once, both sides")

    print("2. Multi-currency: a dollar account, €20 to dollars and back")
    rates = {r["currency"]: Decimal(r["perEuro"]) for r in get(ana, "/v1/fx-rates")["data"]}
    expect(set(rates) >= {"EUR", "USD", "GBP", "CHF", "JPY"} and rates["EUR"] == 1, "rates for five currencies", rates)
    status, usd_account, _ = post(ana, "/v1/accounts", {"currency": "USD"})
    expect(status == 201 and not usd_account.get("iban"), "a USD account opens, with no IBAN", usd_account)
    usd = usd_account["id"]
    status, _, _ = post(ana, "/v1/accounts", {"currency": "EUR"})
    expect(status == 422, "a second euro account is refused", status)
    status, quote, _ = post(ana, "/v1/fx-quotes", {"fromAccountId": eur, "toAccountId": usd, "sellAmountMinor": 2_000})
    expect(status == 201, "a quote for €20", quote)
    rate = Decimal(quote["rate"])
    expect(rate < Decimal(quote["midRate"]), "the rate is the mid less the spread", quote)
    bought = quote["buy"]["amountMinor"]
    expect(bought == int((Decimal("20.00") * rate * 100).to_integral_value(ROUND_DOWN)), "dollars rounded down", quote)
    key = str(uuid.uuid4())
    status, exchanged, _ = post(ana, "/v1/fx-exchanges", {"quoteId": quote["id"]}, key)
    expect(status == 201 and exchanged["type"] == "FX_EXCHANGE", "the exchange goes through", exchanged)
    status, again, _ = post(ana, "/v1/fx-exchanges", {"quoteId": quote["id"]}, key)
    expect(again["id"] == exchanged["id"], "a retry is a replay", again)
    status, refused, _ = post(ana, "/v1/fx-exchanges", {"quoteId": quote["id"]})
    expect(status == 409 and refused["code"] == "QUOTE_ALREADY_USED", "the quote can't be used twice", refused)
    expected -= 2_000
    expect(ana.balance() == expected and balance_of(ana, usd) == bought, "exactly the quoted amounts moved")
    status, back, _ = post(ana, "/v1/fx-quotes", {"fromAccountId": usd, "toAccountId": eur, "sellAmountMinor": bought})
    expect(status == 201 and back["buy"]["amountMinor"] < 2_000, "back to euros, for less (the spread)", back)
    status, _, _ = post(ana, "/v1/fx-exchanges", {"quoteId": back["id"]})
    expect(status == 201, "every dollar goes back")
    expected += back["buy"]["amountMinor"]
    expect(balance_of(ana, usd) == 0 and ana.balance() == expected, "the dollar account is empty")

    print("3. Investing: Bitcoin and gold, bought and sold")
    assets = {a["code"]: a for a in get(ana, "/v1/assets")["data"]}
    expect({"BTC", "ETH", "XAU", "XAG", "AAPL", "MSFT", "NVDA"} <= set(assets), "seven assets with prices", list(assets))
    status, buy, _ = post(ana, "/v1/investment-quotes", {"asset": "BTC", "side": "BUY", "amountMinor": 1_000})
    expect(status == 201 and Decimal(buy["price"]) > Decimal(buy["midPrice"]), "a quote for €10 of Bitcoin", buy)
    units = Decimal(buy["quantity"])
    cost = buy["amount"]["amountMinor"]
    expect(cost == int((units * Decimal(buy["price"]) * 100).to_integral_value(ROUND_UP)) and cost <= 1_000,
           "units rounded down, euros up", buy)
    key = str(uuid.uuid4())
    status, order, _ = post(ana, "/v1/investment-orders", {"quoteId": buy["id"]}, key)
    expect(status == 201 and order["transactionId"].startswith("txn_"), "the order is placed", order)
    status, again, _ = post(ana, "/v1/investment-orders", {"quoteId": buy["id"]}, key)
    expect(again == order, "a retry is a replay", again)
    expected -= cost
    held = get(ana, "/v1/holdings")["data"]
    expect(len(held) == 1 and Decimal(held[0]["quantity"]) == units, "they hold the Bitcoin", held)
    status, gold, _ = post(ana, "/v1/investment-quotes", {"asset": "XAU", "side": "BUY", "quantity": "0.001"})
    status, _, _ = post(ana, "/v1/investment-orders", {"quoteId": gold["id"]})
    expect(status == 201, "and a thousandth of an ounce of gold", gold)
    expected -= gold["amount"]["amountMinor"]

    status, closing, _ = post(ana, "/v1/users/me/close", None)
    expect(status == 422 and closing["code"] == "HOLDINGS_NOT_EMPTY", "they can't close while holding any", closing)

    for asset, quantity in ((h["asset"], h["quantity"]) for h in get(ana, "/v1/holdings")["data"]):
        status, sell, _ = post(ana, "/v1/investment-quotes", {"asset": asset, "side": "SELL", "quantity": quantity})
        expect(status == 201 and Decimal(sell["price"]) < Decimal(sell["midPrice"]), f"a quote to sell all the {asset}", sell)
        status, _, _ = post(ana, "/v1/investment-orders", {"quoteId": sell["id"]})
        expect(status == 201, f"the {asset} is sold")
        expected += sell["amount"]["amountMinor"]
    expect(get(ana, "/v1/holdings")["data"] == [], "nothing is held")
    orders = get(ana, "/v1/investment-orders")["data"]
    expect(len(orders) == 4 and orders[0]["side"] == "SELL", "four orders, newest first", orders)
    types = [t["type"] for t in get(ana, f"/v1/accounts/{eur}/transactions?limit=10")["data"]]
    expect(types[:4].count("INVESTMENT_SELL") == 2 and "INVESTMENT_BUY" in types, "the history shows them", types)

    print("4. The card still pays in euros, from the main account")
    session = open_session(150)
    status, paid, _ = pay(session, ana.card, "m7-tap")
    expect(status == 201 and paid["status"] == "COMPLETED", "a €1.50 tap is approved", paid)
    expected -= 150
    expect(ana.balance() == expected, f"the euro balance is exactly what every step adds up to ({expected})", ana.balance())
    print("M7 checklist passed")


if __name__ == "__main__":
    main()
