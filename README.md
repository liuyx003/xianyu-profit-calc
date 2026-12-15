# xianyu-profit-calc

A small calculator for no-stock Xianyu dropshipping sourced from 1688.

It computes per-order profit after Xianyu's 0.6% service fee, supplier
price and shipping, and flags orders that lose money on remote-region
shipping (e.g. Xinjiang) before you list them.

## Usage

Single listing:

```bash
python3 profit.py --price 15.8 --cost 9.0 --shipping 4.0
# profit: 2.71 CNY

python3 profit.py --price 15.8 --cost 9.0 --shipping 18.0
# profit: -11.29 CNY (LOSS - do not list at this price)
```

Batch mode — check a CSV of candidate listings in one run:

```bash
python3 profit.py --csv candidates.csv
```

```text
手机壳: profit: 2.71 CNY
手机壳（新疆）: profit: -11.29 CNY (LOSS - do not list at this price)
数据线: profit: 3.34 CNY
手机支架: profit: 4.12 CNY
钢化膜: profit: 3.25 CNY
summary: 5 listings, 4 profitable, 1 losing money
best: 手机支架 4.12 CNY
worst: 手机壳（新疆） -11.29 CNY
```

CSV format: `name,price,cost,shipping` (name optional). Exit code is 1
when any listing loses money, so it can gate a screening script.

Minimum viable price — given cost and shipping, print the lowest
listing price that still breaks even (add `--target-profit` for a
target margin):

```bash
python3 profit.py --cost 9.0 --shipping 18.0 --target-profit 3
# minimum listing price: 30.18 CNY
```

Arguments (all in CNY):

| Flag              | Meaning                                   |
|-------------------|-------------------------------------------|
| `--price`         | Xianyu listing price                      |
| `--cost`          | 1688 supplier price                       |
| `--shipping`      | Shipping cost to the buyer                |
| `--csv`           | CSV file of candidate listings            |
| `--target-profit` | Target profit for minimum-price mode      |

## Why

Low-ticket items often look profitable until remote shipping is added.
This tool makes that check one command instead of a spreadsheet.

## Tests

```bash
python3 -m unittest test_profit
```

## Also in this repo: momo-helper

[`momo-helper/`](momo-helper/) is a separate, actively maintained
project: an Android accessibility service plus an MQTT relay that lets a
cloud AI assistant operate the Momo app on a real phone — listing nearby
people, opening chats, sending messages, and reading conversations back
via on-device OCR. It includes lock-screen unlock via Shizuku, a daily
new-greeting rate limiter, diagnostic logging, and a small Python CLI
(`momo_cmd.py`) for driving it. See
[`momo-helper/README.md`](momo-helper/README.md) for architecture and
setup.

## Roadmap

- Built-in remote-region shipping presets (Xinjiang, Tibet, Inner Mongolia…)
- momo-helper: harden phone-to-relay reconnection and OCR accuracy

## License

MIT
