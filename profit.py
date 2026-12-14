#!/usr/bin/env python3
"""Per-order profit calculator for Xianyu dropshipping from 1688."""
import argparse

XIANYU_FEE_RATE = 0.006

def profit(price: float, cost: float, shipping: float) -> float:
    return price * (1 - XIANYU_FEE_RATE) - cost - shipping

def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--price", type=float, required=True, help="listing price (CNY)")
    p.add_argument("--cost", type=float, required=True, help="1688 supplier price (CNY)")
    p.add_argument("--shipping", type=float, required=True, help="shipping to buyer (CNY)")
    a = p.parse_args()
    result = profit(a.price, a.cost, a.shipping)
    print(f"profit: {result:.2f} CNY" + ("  (LOSS - do not list at this price)" if result < 0 else ""))

if __name__ == "__main__":
    main()
