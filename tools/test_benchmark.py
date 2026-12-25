"""Deterministic checks for the release performance gate."""
from concurrent.futures import ThreadPoolExecutor
import json
import random
import threading
import unittest
from unittest.mock import patch

from benchmark import latency_summary
from check_benchmark import assess, check_targets
from test_native import database_delta
from test_soak import (
    ACCOUNT_SECRET, ProcessSampler, SoakAccount, _linux_rss_kib, account_history_matches,
    account_slot, check_profile, main as run_soak, pair_starts, rss_high_water_kib,
)


class BenchmarkTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            dict(backend=name, round=index, target="linuxX64", variant="release", storage="postgres",
                 client="processes", workers=4, requests=4000, warmup_per_worker=100,
                 requests_per_second=10000, p99_ms=1, rss_after_kib=40960, ready_ms=20)
            for name in ("native", "baseline") for index in range(1, 5)
        ]

    def test_database_counters_exclude_startup_and_only_export_valid_totals(self):
        base = dict(pool_acquired_total=3, pool_wait_us_total=9, pool_timeouts_total=0,
                    pool_cancelled_total=0, sql_total=5, sql_duration_us_total=13,
                    transactions_total=2, transaction_duration_us_total=22)
        start = dict(database=base, rpc_total=0)
        current = dict(base, pool_acquired_total=5, pool_wait_us_total=16, sql_total=8, sql="private")
        end = dict(database=current, rpc_total=2, request_id="private")
        counters = database_delta(start, end)
        self.assertEqual(2, counters["rpc_total"])
        self.assertEqual(7, counters["pool_wait_us_total"])
        self.assertEqual(3, counters["sql_total"])
        self.assertNotIn("private", json.dumps(counters))
        self.assertEqual({}, database_delta({}, end))
        for value in (4, True, "private", None):
            current["sql_total"] = value
            self.assertEqual({}, database_delta(start, end))

    def test_soak_checks_the_written_name_without_requiring_it_on_a_later_read(self):
        response = b'{"id":"10001","username":"Soak-1"}'
        check_profile(response)
        check_profile(response, "Soak-1")
        check_profile(b'{"id":"other","username":"Soak-1"}', "Soak-1", subject="other")
        with self.assertRaises(ValueError):
            check_profile(response, "Soak-1", subject="other")
        with self.assertRaises(ValueError):
            check_profile(response, "Soak-2")
        for payload in (b'{"id":"10002","username":"Soak-1"}', b'{"id":"10001"}', b'null', b'invalid'):
            with self.assertRaises(ValueError):
                check_profile(payload)

    def test_account_traffic_is_round_robin_or_seeded_with_a_hot_account(self):
        self.assertEqual([0, 1, 2, 0, 1, 2], [account_slot(i, 3, None, None) for i in range(6)])
        rng = random.Random(0)
        slots = [account_slot(i, 8, 80, rng) for i in range(10000)]
        self.assertEqual(set(range(8)), set(slots))
        self.assertTrue(7800 < slots.count(0) < 8200)

    def test_account_history_requires_traffic_and_a_contiguous_window_per_user(self):
        def sql(*args):
            return "a|2|2|1|2\nb|129|128|2|129\n"

        self.assertTrue(account_history_matches(sql, {"a": 2, "b": 129}))
        self.assertFalse(account_history_matches(sql, {"a": 129, "b": 2}))
        self.assertFalse(account_history_matches(sql, {"a": 2, "b": 129, "c": 0}))
        self.assertFalse(account_history_matches(lambda *args: "b|129|127|2|129", {"b": 129}))

    def test_refresh_waits_for_in_flight_pairs_and_consumes_the_token_once(self):
        first = {"userId": "a", "accessToken": "a" * 64, "refreshToken": "b" * 64}
        second = {"userId": "a", "accessToken": "c" * 64, "refreshToken": "d" * 64}
        with patch("test_soak.account_rpc", side_effect=[True, first, second]) as rpc:
            account = SoakAccount(1234, 0)
            waiting = threading.Event()
            wait = account.condition.wait

            def observe_wait():
                waiting.set()
                return wait(timeout=2)

            def next_pair():
                with account.authorization(5678) as header:
                    return header

            with ThreadPoolExecutor(2) as workers, patch.object(account.condition, "wait", observe_wait):
                with account.authorization(5678) as header:
                    self.assertEqual("Bearer " + first["accessToken"], header)
                    self.assertEqual(header, workers.submit(next_pair).result(timeout=2))
                    account.renew_at = 0
                    pending = workers.submit(next_pair)
                    self.assertTrue(waiting.wait(timeout=2))
                    self.assertEqual(2, rpc.call_count)
                    other = workers.submit(next_pair)
                for task in (pending, other):
                    self.assertEqual("Bearer " + second["accessToken"], task.result(timeout=2))
            self.assertEqual(1, account.refreshes)
            self.assertEqual(3, rpc.call_count)
            port, method, body = rpc.call_args.args
            self.assertEqual((5678, "refresh"), (port, method))
            self.assertEqual({"grant": {"refreshToken": first["refreshToken"]}}, json.loads(body))

    def test_refresh_failure_cannot_reuse_a_consumed_token(self):
        session = {"userId": "a", "accessToken": "a" * 64, "refreshToken": "b" * 64}
        for failure in (TimeoutError(), dict(session, userId="b"), dict(session, accessToken="")):
            with patch("test_soak.account_rpc", side_effect=[True, session, failure]) as rpc:
                account = SoakAccount(1234, 0)
                account.renew_at = 0
                for _ in range(2):
                    with self.assertRaises((RuntimeError, TimeoutError)), account.authorization(5678):
                        self.fail("Invalid session was published")
                self.assertEqual(3, rpc.call_count)
                self.assertEqual(0, account.refreshes)

    def test_process_sampler_keeps_extrema_and_returns_independent_snapshots(self):
        sampler = ProcessSampler(1234)
        values = [{"rss_kib": {"value": n, "source": "procfs"}} if n else {} for n in (20, 45, None, 9, 16)]
        with patch("test_soak.sample_process", side_effect=values):
            sampler._sample()
            first = sampler.summary()
            for _ in range(4):
                sampler._sample()
        self.assertEqual(1, first["rss_kib"]["samples"])
        self.assertFalse(sampler.summary()["connections"]["available"])
        self.assertEqual(dict(available=True, source="procfs", start=20, end=16, min=9, max=45, samples=4),
                         sampler.summary()["rss_kib"])

    def test_account_log_guard_covers_passwords_and_rotated_tokens(self):
        for length in (48, 64):
            self.assertIsNotNone(ACCOUNT_SECRET.search("sensitive=" + "a" * length))
        self.assertIsNone(ACCOUNT_SECRET.search("trace=" + "a" * 32))

    @patch("test_soak.sys.platform", "linux")
    def test_linux_high_water_is_independent_of_sampled_rss(self):
        with patch("test_soak._read_text", return_value="VmHWM: 200 kB\nVmRSS: 120 kB\n"):
            self.assertEqual(120, _linux_rss_kib(1))
            self.assertEqual(200, rss_high_water_kib(1))
        with patch("test_soak._read_text", return_value="VmRSS: 120 kB\n"):
            self.assertIsNone(rss_high_water_kib(1))

    def test_pair_pacing_staggers_workers_skips_missed_periods_and_stops_at_deadline(self):
        # Worker 1 joins 0.1 s late but keeps the shared 0.25 s slot and 0.5 s period.
        with patch("test_soak.time") as clock:
            clock.monotonic.side_effect = [0.1, 0.25, 1.5, 1.55, 1.75]
            starts = pair_starts(1, 2, 4, 0, 2)
            self.assertEqual(3, len(list(starts)))
            self.assertEqual(2, clock.sleep.call_count)
            self.assertAlmostEqual(0.15, clock.sleep.call_args_list[0].args[0])
            self.assertAlmostEqual(0.20, clock.sleep.call_args_list[1].args[0])
        with patch("test_soak.time") as clock:
            clock.monotonic.side_effect = [0, 0.5]
            self.assertEqual([], list(pair_starts(1, 2, 4, 0, 0.5)))

    def run_timed_soak(self, seconds, rate=1):
        args = ["test_soak.py", "linuxArm64", "--storage", "memory", "--workers", "1",
                "--hours", str(seconds / 3600), "--pairs-per-second", str(rate)]
        with patch("sys.argv", args), patch("test_soak.time") as clock, patch("test_soak.finish") as finish, \
                patch("test_soak.running_backend") as backend, patch("test_soak.http.client.HTTPConnection") as http:
            def advance(seconds):
                clock.monotonic.return_value += seconds

            clock.monotonic.return_value = 0
            clock.sleep.side_effect = advance
            clock.perf_counter.return_value = 0
            backend.return_value.__enter__.side_effect = lambda: advance(5) or 8080
            backend.return_value.__exit__.side_effect = lambda *_: advance(3)
            response = http.return_value.getresponse.return_value
            response.status = 200
            response.read.side_effect = [
                json.dumps({"id": "10001", "username": f"Soak-{i}"})
                for i in range(1, rate + 1) for _ in range(2)
            ] + [b"{}"]
            run_soak()
            return finish.call_args.args[0]

    def test_load_window_excludes_slow_startup_and_includes_last_idle_period(self):
        result = self.run_timed_soak(1)
        self.assertEqual(9, result["elapsed_seconds"])
        self.assertEqual(1, result["load_seconds"])
        self.assertEqual(2, result["requests"])
        self.assertEqual(2, result["load_requests_per_second"])

    def test_paced_slots_do_not_drift_past_the_last_full_period(self):
        result = self.run_timed_soak(1, rate=10)
        self.assertEqual(10, result["read_attempts"])
        self.assertEqual(20, result["load_requests_per_second"])

    def test_empty_load_window_is_a_failure(self):
        with patch("test_soak.pair_starts", return_value=[]):
            result = self.run_timed_soak(1)
        self.assertEqual(0, result["requests"])
        self.assertEqual(1, result["other_errors"])
        self.assertEqual(0, result["load_requests_per_second"])

    def test_tail_latency_uses_nearest_rank_and_counts_unrounded_samples(self):
        result = latency_summary([2.0, 1.0, 0.9999] + [0.125] * 997)
        self.assertEqual(0.125, result["p99_ms"])
        self.assertEqual(1.0, result["p99_9_ms"])
        self.assertEqual(2, result["at_least_1ms"])
        self.assertEqual(0.5, latency_summary([0.5])["p99_9_ms"])

    def test_absolute_targets_use_every_run_and_decimal_peak_even_if_end_rss_is_low(self):
        runs = [dict(row, p99_ms=0.999, rss_after_kib=19000, rss_high_water_kib=29296) for row in self.rows]
        self.assertEqual([], check_targets(runs, "native")["failures"])
        runs[0]["p99_ms"] = 1.0
        runs[1]["rss_high_water_kib"] = 29297
        self.assertEqual(["p99_ms", "peak_bytes"], check_targets(runs, "native")["failures"])
        self.assertEqual([], check_targets(runs, "baseline")["failures"])
        for missing in (None, 0, True):
            runs[0]["rss_high_water_kib"] = missing
            with self.assertRaises(ValueError):
                check_targets(runs, "native")

    def test_soak_target_includes_writes_and_workload_errors(self):
        row = dict(self.rows[0], p99_ms=0.8, rss_high_water_kib=20000, errors=0, other_errors=1,
                   readiness_failures=0, latency_ms={"read": {"p99": 0.6}, "write": {"p99": 1.1}})
        self.assertEqual(["workload_errors", "write_p99_ms"], check_targets([row], "native")["failures"])
        with self.assertRaises(ValueError):
            check_targets([row], "absent")

    def test_median_tolerates_one_outlier_but_catches_repeated_regressions(self):
        self.rows[0].update(requests_per_second=100, p99_ms=10, rss_after_kib=100000)
        self.assertEqual([], assess(self.rows, "baseline")["regressions"])
        for row in self.rows[1:4]:
            row.update(requests_per_second=7400, p99_ms=1.6, rss_after_kib=53000)
        self.assertEqual(["requests_per_second", "p99_ms", "rss_after_kib"],
                         assess(self.rows, "baseline")["regressions"])

    def test_incomplete_or_incompatible_samples_do_not_pass(self):
        for rows in (self.rows[:-1], self.rows + self.rows[:1],
                     [dict(self.rows[0], workers=8)] + self.rows[1:],
                     [dict(self.rows[0], idle_seconds=2)] + self.rows[1:],
                     [dict(self.rows[0], pool_size=4)] + self.rows[1:],
                     [dict(self.rows[0], gc_trigger_percent=51)] + self.rows[1:],
                     [dict(self.rows[0], malloc_arenas=2)] + self.rows[1:],
                     [dict(self.rows[0], rss_after_kib=None)] + self.rows[1:],
                     [dict(self.rows[0], p99_ms=float("nan"))] + self.rows[1:]):
            with self.assertRaises(ValueError):
                assess(rows, "baseline")


if __name__ == "__main__":
    unittest.main()
