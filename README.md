# xianyu-profit-calc

A small calculator for no-stock Xianyu dropshipping sourced from 1688.
It computes per-order profit after Xianyu's 0.6% service fee, supplier
price and shipping, and flags orders that lose money on remote-region
shipping (e.g. Xinjiang) before you list them.

## Usage

    python3 profit.py --price 15.8 --cost 9.0 --shipping 4.0
    python3 profit.py --price 15.8 --cost 9.0 --shipping 18.0

## Why

Low-ticket items often look profitable until remote shipping is added.
This tool makes that check one command instead of a spreadsheet.
