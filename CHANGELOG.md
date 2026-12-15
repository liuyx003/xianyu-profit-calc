# Changelog

## v0.2.0 - 2026-12-15

- Batch mode: check a CSV of candidate listings in one run
  (`--csv`), with per-listing profit, a profitable/losing summary,
  best and worst picks, and exit code 1 when any listing loses money.
- Minimum viable price: given cost and shipping, print the lowest
  listing price that breaks even; `--target-profit` adds a target
  margin.
- Example `candidates.csv` included.
- Tests expanded to 10 (function and CLI), all passing.
- Single-listing usage and output unchanged.

## v0.1.0 - 2026-12-14

- Initial release: per-order profit calculation for Xianyu dropshipping
  sourced from 1688, including Xianyu's 0.6% service fee.
- Loss warning when an order would lose money (e.g. remote-region shipping).
- Unit and CLI tests (`test_profit.py`).
