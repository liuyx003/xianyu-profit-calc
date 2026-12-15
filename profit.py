#!/usr/bin/env python3

"""Per-order profit calculator for Xianyu dropshipping from 1688."""

import argparse
import csv
import sys

XIANYU_FEE_RATE = 0.006


def profit(price: float, cost: float, shipping: float) -> float:
    return price * (1 - XIANYU_FEE_RATE) - cost - shipping


def min_price(cost: float, shipping: float, target_profit: float = 0.0) -> float:
    """Lowest listing price that still earns target_profit after the fee."""
    return (cost + shipping + target_profit) / (1 - XIANYU_FEE_RATE)


def check_row(name: str, price: float, cost: float, shipping: float) -> str:
    result = profit(price, cost, shipping)
    label = f"{name}: " if name else ""
    flag = " (LOSS - do not list at this price)" if result < 0 else ""
    return f"{label}profit: {result:.2f} CNY{flag}"


def run_batch(path: str) -> int:
    """Check a CSV of candidate listings: name,price,cost,shipping.

    The name column is optional. Prints one line per row plus a summary.
    Returns 0 when every row is profitable, 1 when any row loses money.
    """
    rows = []
    with open(path, newline="", encoding="utf-8-sig") as f:
        for row in csv.DictReader(f):
            rows.append(
                (
                    (row.get("name") or "").strip(),
                    float(row["price"]),
                    float(row["cost"]),
                    float(row["shipping"]),
                )
            )

    results = []
    for name, price, cost, shipping in rows:
        result = profit(price, cost, shipping)
        results.append((name, result))
        print(check_row(name, price, cost, shipping))

    losses = [r for r in results if r[1] < 0]
    print(
        f"summary: {len(results)} listings, "
        f"{len(results) - len(losses)} profitable, {len(losses)} losing money"
    )
    if results:
        best = max(results, key=lambda r: r[1])
        worst = min(results, key=lambda r: r[1])
        print(f"best: {best[0] or '(unnamed)'} {best[1]:.2f} CNY")
        print(f"worst: {worst[0] or '(unnamed)'} {worst[1]:.2f} CNY")
    return 1 if losses else 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--price", type=float, help="listing price (CNY)")
    p.add_argument("--cost", type=float, help="1688 supplier price (CNY)")
    p.add_argument("--shipping", type=float, help="shipping to buyer (CNY)")
    p.add_argument(
        "--target-profit",
        type=float,
        default=0.0,
        help="with --cost/--shipping and no --price: profit the minimum price must earn (CNY)",
    )
    p.add_argument(
        "--csv",
        metavar="FILE",
        help="batch-check candidate listings from a CSV (name,price,cost,shipping)",
    )
    a = p.parse_args(argv)

    if a.csv:
        return run_batch(a.csv)

    if a.cost is None or a.shipping is None:
        p.error("--cost and --shipping are required (or use --csv)")

    if a.price is None:
        price = min_price(a.cost, a.shipping, a.target_profit)
        print(f"minimum listing price: {price:.2f} CNY")
        return 0

    print(check_row("", a.price, a.cost, a.shipping))
    return 0


if __name__ == "__main__":
    sys.exit(main())
