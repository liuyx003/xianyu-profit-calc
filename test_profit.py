"""Tests for profit.py.

Run with either:
    python3 -m pytest test_profit.py
    python3 -m unittest test_profit
"""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from profit import XIANYU_FEE_RATE, min_price, profit

HERE = Path(__file__).resolve().parent


class TestProfitFunction(unittest.TestCase):
    def test_profitable_order(self):
        # 15.8 * 0.994 - 9.0 - 4.0 = 2.7052
        self.assertAlmostEqual(profit(15.8, 9.0, 4.0), 2.7052, places=4)

    def test_remote_shipping_turns_order_into_loss(self):
        # Same listing, Xinjiang-level shipping: 15.7052 - 9.0 - 18.0 = -11.2948
        self.assertAlmostEqual(profit(15.8, 9.0, 18.0), -11.2948, places=4)

    def test_fee_is_applied_to_price(self):
        # With zero cost and shipping, only the 0.6% Xianyu fee is deducted.
        self.assertAlmostEqual(profit(100.0, 0.0, 0.0), 100.0 * (1 - XIANYU_FEE_RATE))

    def test_break_even(self):
        # price * 0.994 == cost + shipping
        self.assertAlmostEqual(profit(100.0, 60.0, 39.4), 0.0, places=6)


class TestMinPrice(unittest.TestCase):
    def test_min_price_breaks_even(self):
        price = min_price(9.0, 4.0)
        self.assertAlmostEqual(profit(price, 9.0, 4.0), 0.0, places=6)

    def test_min_price_with_target_profit(self):
        price = min_price(9.0, 18.0, target_profit=3.0)
        self.assertAlmostEqual(profit(price, 9.0, 18.0), 3.0, places=6)
        # (9 + 18 + 3) / 0.994 = 30.181...
        self.assertAlmostEqual(price, 30.1811, places=3)


class TestCommandLine(unittest.TestCase):
    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, str(HERE / "profit.py"), *args],
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()

    def test_cli_profitable(self):
        out = self.run_cli("--price", "15.8", "--cost", "9.0", "--shipping", "4.0")
        self.assertEqual(out, "profit: 2.71 CNY")

    def test_cli_loss_warns(self):
        out = self.run_cli("--price", "15.8", "--cost", "9.0", "--shipping", "18.0")
        self.assertEqual(out, "profit: -11.29 CNY (LOSS - do not list at this price)")

    def test_cli_minimum_price(self):
        out = self.run_cli("--cost", "9.0", "--shipping", "18.0", "--target-profit", "3")
        self.assertEqual(out, "minimum listing price: 30.18 CNY")


class TestBatchCsv(unittest.TestCase):
    def test_batch_flags_losses_and_summarises(self):
        csv_text = (
            "name,price,cost,shipping\n"
            "phone case,15.8,9.0,4.0\n"
            "phone case (Xinjiang),15.8,9.0,18.0\n"
            "cable,9.9,3.5,3.0\n"
        )
        with tempfile.NamedTemporaryFile(
            "w", suffix=".csv", delete=False, encoding="utf-8"
        ) as f:
            f.write(csv_text)
            path = f.name
        proc = subprocess.run(
            [sys.executable, str(HERE / "profit.py"), "--csv", path],
            capture_output=True,
            text=True,
        )
        # One row loses money, so the exit code is 1.
        self.assertEqual(proc.returncode, 1)
        out = proc.stdout
        self.assertIn("phone case: profit: 2.71 CNY", out)
        self.assertIn("phone case (Xinjiang): profit: -11.29 CNY (LOSS", out)
        self.assertIn("summary: 3 listings, 2 profitable, 1 losing money", out)
        self.assertIn("worst: phone case (Xinjiang) -11.29 CNY", out)

    def write_csv(self, csv_text):
        with tempfile.NamedTemporaryFile(
            "w", suffix=".csv", delete=False, encoding="utf-8"
        ) as f:
            f.write(csv_text)
            return f.name

    def test_batch_sort_most_profitable_first(self):
        path = self.write_csv(
            "name,price,cost,shipping\n"
            "cable,9.9,3.5,3.0\n"
            "phone case (Xinjiang),15.8,9.0,18.0\n"
            "phone case,15.8,9.0,4.0\n"
        )
        proc = subprocess.run(
            [sys.executable, str(HERE / "profit.py"), "--csv", path, "--sort"],
            capture_output=True,
            text=True,
        )
        lines = proc.stdout.strip().splitlines()
        self.assertTrue(lines[0].startswith("cable:"))
        self.assertTrue(lines[2].startswith("phone case (Xinjiang):"))

    def test_batch_out_writes_results_csv(self):
        path = self.write_csv(
            "name,price,cost,shipping\n"
            "phone case,15.8,9.0,4.0\n"
            "phone case (Xinjiang),15.8,9.0,18.0\n"
        )
        with tempfile.NamedTemporaryFile(suffix=".csv", delete=False) as f:
            out_path = f.name
        subprocess.run(
            [sys.executable, str(HERE / "profit.py"), "--csv", path, "--out", out_path],
            capture_output=True,
            text=True,
        )
        text = Path(out_path).read_text(encoding="utf-8")
        self.assertIn("name,price,cost,shipping,profit,verdict,min_price", text)
        self.assertIn("phone case,15.80,9.00,4.00,2.71,profitable,13.08", text)
        self.assertIn("phone case (Xinjiang),15.80,9.00,18.00,-11.29,loss,27.16", text)


if __name__ == "__main__":
    unittest.main()
