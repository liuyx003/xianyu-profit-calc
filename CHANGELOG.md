# Changelog

## v0.3.0 - 2026-12-29

- Batch mode: `--sort` prints candidate listings most-profitable first.
- Batch mode: `--out FILE` writes results to a CSV with profit, verdict
  (profitable/loss) and each row's minimum break-even price.
- 12 tests passing; single-listing and plain batch output unchanged.

## v0.2.0 - 2026-12-15

- Batch CSV mode with profit summary and loss flagging.
- Minimum viable price calculation with optional target profit.
- 10 tests passing; single-listing usage unchanged.

## v0.1.0 - 2026-12-14

- Initial release: per-order profit calculation for Xianyu dropshipping
  sourced from 1688, including Xianyu's 0.6% service fee.
- Loss warning when an order would lose money (e.g. remote-region shipping).
- Unit and CLI tests (`test_profit.py`).
