# xianyu-profit-calc

A small calculator for no-stock Xianyu dropshipping sourced from 1688.

It computes per-order profit after Xianyu's 0.6% service fee, supplier
price and shipping, and flags orders that lose money on remote-region
shipping (e.g. Xinjiang) before you list them.

## Usage

```bash
python3 profit.py --price 15.8 --cost 9.0 --shipping 4.0
# profit: 2.71 CNY

python3 profit.py --price 15.8 --cost 9.0 --shipping 18.0
# profit: -11.29 CNY (LOSS - do not list at this price)

python3 profit.py --cost 9.0 --shipping 18.0 --target-profit 3
# minimum listing price: 30.18 CNY

python3 profit.py --csv candidates.csv --sort --out results.csv
# rows most-profitable first; results.csv adds profit, verdict and
# each row's minimum break-even price
```

Arguments (all in CNY):

| Flag         | Meaning                        |
|--------------|--------------------------------|
| `--price`    | Xianyu listing price           |
| `--cost`     | 1688 supplier price            |
| `--shipping` | Shipping cost to the buyer     |

## Why

Low-ticket items often look profitable until remote shipping is added.
This tool makes that check one command instead of a spreadsheet.

## Tests

```bash
python3 -m unittest test_profit
```

Batch flags: `--csv FILE` checks a CSV of candidates
(name,price,cost,shipping), `--sort` prints most-profitable first, and
`--out FILE` writes profit, verdict and minimum break-even price per row.

## Roadmap

- Built-in remote-region shipping presets (Xinjiang, Tibet, Inner Mongolia…)
- Return-cost allowance: factor expected return shipping into profit

## License

MIT
