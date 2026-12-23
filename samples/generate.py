#!/usr/bin/env python3
"""Writes the synthetic sample files in this folder. Nothing in them comes from a real business.

The output depends only on SEED and the scenarios below, so running this again changes nothing:

    python3 samples/generate.py
"""
import csv
import random
from collections import defaultdict
from datetime import date, datetime, timedelta, timezone
from decimal import ROUND_HALF_UP, Decimal
from pathlib import Path
from zoneinfo import ZoneInfo

SEED = 20261101
FIRST, LAST = date(2026, 11, 2), date(2026, 12, 18)
MONTH_END = date(2026, 11, 30)
OVERLAP_FROM = date(2026, 11, 27)
HOLIDAYS = {date(2026, 11, 11), date(2026, 11, 26)}
SHOP_ZONE = ZoneInfo("America/Chicago")
DECIMALS = {"USD": 2, "EUR": 2, "JPY": 0, "KWD": 3}
ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
PRICES = ["4.50", "6.25", "12.00", "14.80", "18.40", "22.00", "24.95", "31.60", "38.00", "45.00", "52.75", "64.00", "89.90", "120.00"]

rng = random.Random(SEED)


def money(value, currency="USD"):
    return Decimal(value).quantize(Decimal(1).scaleb(-DECIMALS[currency]), ROUND_HALF_UP)


def token(prefix, length=10):
    return prefix + "".join(rng.choice(ALPHABET) for _ in range(length))


def is_business_day(day):
    return day.weekday() < 5 and day not in HOLIDAYS


def business_days_after(day, count):
    while count:
        day += timedelta(days=1)
        count -= is_business_day(day)
    return day


sales, entries, payouts, bank = [], [], [], []


def sale(order, at, amount, currency="USD", tender="card", payment_id=""):
    row = dict(order_id=str(order), sold_at=at, amount=money(amount, currency), currency=currency, tender=tender, payment_id=payment_id)
    sales.append(row)
    return row


def entry(kind, at, gross, currency="USD", order="", parent="", fee=None, net=None, payable=True):
    gross = money(gross, currency)
    if fee is None:
        fee = money(gross * Decimal("0.029") + (Decimal("0.30") if DECIMALS[currency] == 2 else 0), currency) if kind == "charge" else money(0, currency)
    fee = money(fee, currency)
    prefix = {"charge": "ch_", "refund": "re_", "chargeback": "cb_"}[kind]
    row = dict(entry_id=token(prefix), type=kind, at=at, order_id=str(order), charge_id=parent, gross=gross, fee=fee,
               net=money(net, currency) if net is not None else gross - fee, currency=currency, payout_id="", payable=payable)
    entries.append(row)
    return row


def line(day, amount, description, reference="", currency="USD"):
    bank.append(dict(booked_on=day, description=description, reference=reference, amount=money(amount, currency), currency=currency))


def at(day, hour, minute, second=0):
    return datetime(day.year, day.month, day.day, hour, minute, second, tzinfo=SHOP_ZONE)


# A normal shop: six days a week, mostly card sales with an order number on the charge.
order_number = 1001
ordinary = []
day = FIRST
while day <= LAST:
    if day.weekday() < 6 and day not in HOLIDAYS:
        for _ in range(rng.randint(5, 9)):
            moment = at(day, rng.randint(9, 18), rng.randint(0, 59), rng.randint(0, 59))
            amount = rng.choice(PRICES)
            if rng.random() < 0.12:
                sale(order_number, moment, amount, tender="cash")
            else:
                sold = sale(order_number, moment, amount)
                charge = entry("charge", moment + timedelta(seconds=rng.randint(3, 40)), amount, order=order_number)
                ordinary.append((sold, charge))
            order_number += 1
    day += timedelta(days=1)


def pick(day):
    """An ordinary card sale of that day that no scenario has used yet."""
    found = next(pair for pair in ordinary if pair[0]["sold_at"].date() == day and pair[0]["amount"] >= 12)
    ordinary.remove(found)
    return found


# Problems between the shop and the processor.
sold, charge = pick(date(2026, 11, 5))                        # sale never charged
entries.remove(charge)

entry("charge", at(date(2026, 11, 6), 15, 12), "36.00", order="WEB-7731")   # charge without a sale

sold, charge = pick(date(2026, 11, 10))                       # charged less than the sale
charge["gross"] = sold["amount"] - money("7.50")
charge["net"] = charge["gross"] - charge["fee"]

sold, charge = pick(date(2026, 11, 12))                       # charged more than the sale
charge["gross"] = sold["amount"] + money("9.00")
charge["net"] = charge["gross"] - charge["fee"]

sold, charge = pick(date(2026, 11, 13))                       # charged twice, not refunded
entry("charge", charge["at"] + timedelta(minutes=2), sold["amount"], order=sold["order_id"])

sold, charge = pick(date(2026, 11, 16))                       # charged twice, second charge refunded: no problem
second = entry("charge", charge["at"] + timedelta(minutes=1), sold["amount"], order=sold["order_id"])
entry("refund", at(date(2026, 11, 17), 9, 30), -sold["amount"], parent=second["entry_id"])

sold, charge = pick(date(2026, 11, 14))                       # an ordinary return: no problem
entry("refund", at(date(2026, 11, 20), 11, 5), -sold["amount"], parent=charge["entry_id"])

sold, charge = pick(date(2026, 11, 9))                        # refunded, then charged back as well
entry("refund", at(date(2026, 11, 12), 10, 0), -sold["amount"], parent=charge["entry_id"])
entry("chargeback", at(date(2026, 12, 2), 10, 0), -sold["amount"], parent=charge["entry_id"], fee="15.00")

entry("refund", at(date(2026, 11, 4), 16, 45), "-52.75", parent="ch_Oct26charge")   # refund of an October charge

sold, charge = pick(date(2026, 11, 18))                       # net does not follow from gross and fee
charge["net"] += money("0.90")

for order, minute in ((order_number, 2), (order_number + 1, 6)):   # two equal sales, one charge without an order number
    sale(order, at(date(2026, 12, 3), 8, minute), "4.50")
order_number += 2
entry("charge", at(date(2026, 12, 3), 8, 5), "4.50")

sale(order_number, at(date(2026, 12, 4), 8, 40), "27.35")     # one of each, no order number: matched by amount and time
entry("charge", at(date(2026, 12, 4), 8, 41), "27.35")
order_number += 1

sale("EU-204", at(date(2026, 12, 8), 12, 0), "40.00", "EUR")  # sold in euros, charged in dollars
entry("charge", at(date(2026, 12, 8), 12, 0, 20), "46.90", order="EU-204")

for sold, charge in (pick(date(2026, 12, 1)), pick(date(2026, 12, 2))):   # held by the processor, never paid out
    charge["payable"] = False

# The processor pays out each day's entries on the next day.
by_day = defaultdict(list)
for row in entries:
    if row["payable"]:
        by_day[row["at"].date()].append(row)

for day, rows in sorted(by_day.items()):
    initiated = day + timedelta(days=1)
    if initiated > LAST:
        continue
    identifier = token("po_")
    for row in rows:
        row["payout_id"] = identifier
    payouts.append(dict(payout_id=identifier, initiated_on=initiated, amount=sum(row["net"] for row in rows), currency="USD"))

payout_on = {row["initiated_on"]: row for row in payouts}


def descriptor(payout, style):
    if style == "full":
        return "EXAMPLEPAY DES:PAYOUT ID:" + payout["payout_id"].upper(), ""
    if style == "short":
        return "EXAMPLEPAY PAYOUT", payout["payout_id"].replace("_", "").upper()[:9]
    return "EXAMPLEPAY DEPOSIT", ""


special = {date(2026, 11, 10), date(2026, 11, 13), date(2026, 11, 17), date(2026, 11, 18), date(2026, 11, 20), date(2026, 11, 24),
           date(2026, 12, 5), date(2026, 12, 6), date(2026, 12, 9)}
for initiated, payout in payout_on.items():
    if initiated not in special:
        booked = business_days_after(initiated, rng.choice([1, 1, 2]))
        line(booked, payout["amount"], *descriptor(payout, rng.choice(["full", "full", "short", "short", "none"])))

# Problems between the processor and the bank.
# 10 November: the payout never arrives.
payout = payout_on[date(2026, 11, 13)]                        # the bank kept a fee
line(date(2026, 11, 16), payout["amount"] - money("15.00"), *descriptor(payout, "full"))
payout = payout_on[date(2026, 11, 17)]                        # more arrived than was sent
line(date(2026, 11, 18), payout["amount"] + money("20.00"), *descriptor(payout, "full"))
payout = payout_on[date(2026, 11, 18)]                        # booked twice
line(date(2026, 11, 19), payout["amount"], *descriptor(payout, "full"))
line(date(2026, 11, 20), payout["amount"], *descriptor(payout, "full"))
payout = payout_on[date(2026, 11, 20)]                        # arrived seven business days late
line(date(2026, 12, 2), payout["amount"], *descriptor(payout, "full"))
payout = payout_on[date(2026, 11, 24)]                        # a reserve was held back without an entry
payout["amount"] -= money("50.00")
line(date(2026, 11, 25), payout["amount"], *descriptor(payout, "full"))
line(date(2026, 12, 8), payout_on[date(2026, 12, 5)]["amount"] + payout_on[date(2026, 12, 6)]["amount"], "EXAMPLEPAY WEEKEND")   # two payouts in one line
payout = payout_on[date(2026, 12, 9)]                         # one payout in two lines
line(date(2026, 12, 10), money("100.00"), "EXAMPLEPAY PART 1")
line(date(2026, 12, 11), payout["amount"] - money("100.00"), "EXAMPLEPAY PART 2")
line(date(2026, 11, 23), "75.00", "EXAMPLEPAY PROMO CREDIT")   # nobody announced this

# Other bank activity, which is not the processor's.
for day, amount, text in ((date(2026, 11, 2), "-1850.00", "RENT UNIT B"), (date(2026, 11, 9), "312.40", "CASH DEPOSIT BRANCH 12"),
                          (date(2026, 11, 16), "-420.15", "GREEN VALLEY WHOLESALE"), (date(2026, 11, 30), "-12.00", "ACCOUNT FEE"),
                          (date(2026, 12, 1), "-1850.00", "RENT UNIT B"), (date(2026, 12, 7), "268.90", "CASH DEPOSIT BRANCH 12"),
                          (date(2026, 12, 7), "-25.00", "PARKING"), (date(2026, 12, 7), "-25.00", "PARKING"),
                          (date(2026, 12, 18), "-388.20", "GREEN VALLEY WHOLESALE")):
    line(day, amount, text)


def foreign(currency, day, order, amount, payout_day, deposit_day=None, note="", amount_at_bank=None):
    """A sale, its charge, and a payout of its own in another currency."""
    sale(order, at(day, 13, 0), amount, currency)
    charge = entry("charge", at(day, 13, 0, 15), amount, currency, order=order)
    charge["payout_id"] = token("po_")
    payouts.append(dict(payout_id=charge["payout_id"], initiated_on=payout_day, amount=charge["net"], currency=currency))
    if deposit_day:
        line(deposit_day, charge["net"], "EXAMPLEPAY " + (note or charge["payout_id"].upper()), currency=currency)


# Yen has no decimals and the dinar has three. The two equal yen payouts arrive without a reference.
foreign("JPY", date(2026, 12, 7), "JP-301", "12000", date(2026, 12, 8), date(2026, 12, 10), "TRANSFER")
foreign("JPY", date(2026, 12, 8), "JP-302", "12000", date(2026, 12, 9), date(2026, 12, 11), "TRANSFER")
foreign("JPY", date(2026, 12, 9), "JP-303", "4800", date(2026, 12, 10), date(2026, 12, 14))
foreign("KWD", date(2026, 12, 9), "KW-401", "18.750", date(2026, 12, 10), date(2026, 12, 14))


def write(path, header, rows, extra=()):
    path = Path(__file__).parent / path
    path.parent.mkdir(exist_ok=True)
    with path.open("w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(header)
        writer.writerows(rows)
        for raw in extra:
            file.write(raw + "\r\n")


def thousands(amount):
    return f"{amount:,}"


def accounting(amount):
    """As many banks print it: 1,234.56 and (1,234.56)."""
    return f"({-amount:,})" if amount < 0 else f"{amount:,}"


def sales_rows(first, last):
    chosen = [s for s in sales if first <= s["sold_at"].date() <= last]
    return [(s["order_id"], s["sold_at"].strftime("%Y-%m-%d %H:%M:%S"), thousands(s["amount"]), s["currency"], s["tender"], s["payment_id"])
            for s in sorted(chosen, key=lambda s: s["sold_at"])]


def processor_rows(first, last, exported_on):
    known = {p["payout_id"] for p in payouts if p["initiated_on"] <= exported_on}
    chosen = [e for e in entries if first <= e["at"].date() <= last]
    return [(e["entry_id"], e["type"], e["at"].astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), e["order_id"], e["charge_id"],
             e["gross"], e["fee"], e["net"], e["currency"], e["payout_id"] if e["payout_id"] in known else "")
            for e in sorted(chosen, key=lambda e: e["at"])]


def payout_rows(first, last):
    chosen = [p for p in payouts if first <= p["initiated_on"] <= last]
    return [(p["payout_id"], p["initiated_on"], thousands(p["amount"]), p["currency"]) for p in sorted(chosen, key=lambda p: p["initiated_on"])]


def bank_rows(first, last, currency="USD"):
    chosen = [b for b in bank if first <= b["booked_on"] <= last and b["currency"] == currency]
    return [(b["booked_on"], b["description"], b["reference"], accounting(b["amount"]), b["currency"]) for b in sorted(chosen, key=lambda b: b["booked_on"])]


SALES = ("order_id", "sold_at", "amount", "currency", "tender", "payment_id")
PROCESSOR = ("entry_id", "type", "created_at", "order_id", "charge_id", "gross", "fee", "net", "currency", "payout_id")
PAYOUTS = ("payout_id", "initiated_on", "amount", "currency")
BANK = ("booked_on", "description", "reference", "amount", "currency")

write("2026-11/synthetic-sales-2026-11.csv", SALES, sales_rows(FIRST, MONTH_END), extra=[
    "X-1,2026-11-30 17:58:00,twelve,USD,card,",
    "X-2,30/11/2026,12.00,USD,card,",
    "X-3,2026-11-30 17:59:00,0.00,USD,card,",
    "X-4,2026-11-30 17:59:30,12.005,USD,card,"])
write("2026-11/synthetic-processor-2026-11.csv", PROCESSOR, processor_rows(FIRST, MONTH_END, MONTH_END))
write("2026-11/synthetic-payouts-2026-11.csv", PAYOUTS, payout_rows(FIRST, MONTH_END))
write("2026-11/synthetic-bank-2026-11.csv", BANK, bank_rows(FIRST, MONTH_END))

# The December processor and bank exports overlap November, as real ones do.
write("2026-12/synthetic-sales-2026-12.csv", SALES, sales_rows(MONTH_END + timedelta(days=1), LAST))
write("2026-12/synthetic-processor-2026-12.csv", PROCESSOR, processor_rows(OVERLAP_FROM, LAST, LAST))
write("2026-12/synthetic-payouts-2026-12.csv", PAYOUTS, payout_rows(MONTH_END + timedelta(days=1), LAST))
write("2026-12/synthetic-bank-2026-12.csv", BANK, bank_rows(OVERLAP_FROM, LAST))
write("2026-12/synthetic-bank-jpy-2026-12.csv", BANK, bank_rows(FIRST, LAST, "JPY"))
write("2026-12/synthetic-bank-kwd-2026-12.csv", BANK, bank_rows(FIRST, LAST, "KWD"))

# The shop later sent these two orders again. One is unchanged, the other has a new amount.
unchanged, changed = sales_rows(date(2026, 12, 14), date(2026, 12, 14))[:2]
write("2026-12/synthetic-sales-resent.csv", SALES, [unchanged, changed[:2] + (thousands(money(changed[2]) + 3),) + changed[3:]])
