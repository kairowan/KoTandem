"""Deterministic checks for the release performance gate."""
from concurrent.futures import ThreadPoolExecutor
import argparse
import io
import json
import multiprocessing
from pathlib import Path
import random
import socket
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from benchmark import TIMESTAMP_NS, TIMESPEC, first_byte_ms, latency_summary, scheduler_snapshot, socket_summary
from benchmark import main as run_benchmark
from check_benchmark import assess, check_targets
from test_native import database_delta, stream_snapshots
from test_soak import (
    ACCOUNT_SECRET, ProcessSampler, SoakAccount, _linux_rss_kib, account_history_matches,
    Samples, account_slot, backend_settings, check_backend_options, check_profile, gc_summary, gc_thread_cpu_ms, main as run_soak, pair_starts,
    profile_commit_window, profile_lock_summary, rss_high_water_kib, sample_process, service_affinity, workload_time,
)


def record_pair(account, samples, barrier):
    renewed = {"userId": "a", "accessToken": "c" * 64, "refreshToken": "d" * 64}
    barrier.wait()
    with patch("test_soak.account_rpc", return_value=renewed), account.authorization(1234) as header:
        if header != "Bearer " + "c" * 64:
            raise ValueError("Unexpected credentials")
        samples.add(0.5)
        barrier.wait()
        samples.add(1.5)


class BenchmarkTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            dict(backend=name, round=index, target="linuxX64", variant="release", storage="postgres",
                 client="processes", workers=4, requests=4000, warmup_per_worker=100,
                 requests_per_second=10000, p99_ms=1, rss_after_kib=40960, ready_ms=20)
            for name in ("native", "baseline") for index in range(1, 5)
        ]

    @patch("benchmark.time_ns", return_value=2_001_000_000)
    def test_receive_timestamp_requires_an_intact_first_byte_within_the_request(self, _):
        sock = Mock()
        stamp = (socket.SOL_SOCKET, TIMESTAMP_NS, TIMESPEC.pack(2, 500_000))
        sock.recvmsg.return_value = b"H", [stamp], 0, None
        self.assertEqual(0.5, first_byte_ms(sock, 2_000_000_000))
        sock.recvmsg.assert_called_once_with(1, socket.CMSG_SPACE(TIMESPEC.size), socket.MSG_PEEK)
        for data, controls, flags in ((b"", [stamp], 0), (b"H", [], 0), (b"H", [stamp], socket.MSG_CTRUNC),
                                      (b"H", [(socket.SOL_SOCKET, TIMESTAMP_NS, b"short")], 0)):
            sock.recvmsg.return_value = data, controls, flags, None
            with self.assertRaises(RuntimeError):
                first_byte_ms(sock, 2_000_000_000)
        sock.recvmsg.return_value = b"H", [stamp], 0, None
        with self.assertRaises(RuntimeError):
            first_byte_ms(sock, 2_000_600_000)

    def test_socket_summary_pairs_phases_and_uses_only_slow_requests_for_means(self):
        fast = [(0.9, 0.2)]
        self.assertIsNone(socket_summary(fast)["slow_mean_to_first_byte_ms"])
        summary = socket_summary(fast + [(1, 0.1), (2, 1.8)])
        self.assertEqual(2, summary["slow_count"])
        self.assertEqual(0.95, summary["slow_mean_to_first_byte_ms"])
        self.assertEqual(0.55, summary["slow_mean_after_first_byte_ms"])
        self.assertEqual(0.9, summary["after_first_byte"]["p99_ms"])

    def test_diagnostic_rows_cannot_pass_either_gate(self):
        for field in ("socket_timing", "gc_timing", "profile_locks", "profile_commit_window", "event_loop_comparison", "rust_probe", "combined_profile_rename"):
            rows = [dict(self.rows[0], **{field: {}}), *self.rows[1:]]
            with self.assertRaisesRegex(ValueError, "diagnostics"):
                assess(rows, "baseline")
            with self.assertRaisesRegex(ValueError, "diagnostics"):
                check_targets(rows, "native")

    def test_gc_pauses_clip_at_request_boundaries_and_count_each_concurrent_request_once(self):
        epochs = [(5, 100_000, 400_000, 900_000, 1_200_000), (7, 2_000_000, 2_400_000, 0, 0)]
        report = gc_summary(epochs, {
            "read": [(0, 100_000), (0, 1_000_000), (400_000, 900_000), (2_100_000, 2_200_000)],
            "write": [(200_000, 2_100_000), (2_400_000, 3_600_000)],
        })
        self.assertEqual(2, report["observed_epochs"])
        self.assertEqual(1, report["missed_epochs"])
        self.assertEqual(dict(requests=4, overlapping=2, slow=1, slow_overlapping=1,
                              slow_total_ms=1.0, slow_overlap_ms=0.4, p99_excluding_pause_ms=0.6), report["read"])
        self.assertEqual(dict(requests=2, overlapping=1, slow=2, slow_overlapping=1,
                              slow_total_ms=3.1, slow_overlap_ms=0.6, p99_excluding_pause_ms=1.3), report["write"])

    def test_heap_diagnostics_include_warmup_and_reject_gaps(self):
        records = [(1, 1, 2, 0, 0, 4000, 3000, 9), (2, 4, 5, 0, 0, 3900, 2000, 11)]
        requests = {"read": [(1, 10)]}
        report = gc_summary(records, requests, warmup=1, cpu_ms=10)
        self.assertEqual(10_000, report["epochs_per_10k"])
        self.assertEqual(450, report["inter_gc_bytes_per_request"])
        self.assertEqual(10, report["swept_objects_per_request"])
        self.assertEqual(10, report["gc_thread_cpu_ms"])
        missing = gc_summary([records[0], (3, *records[1][1:])], requests)
        self.assertIsNone(missing["inter_gc_bytes_per_request"])
        self.assertIsNone(missing["swept_objects_per_request"])

    def test_heap_settings_require_a_probe_and_ordered_bounds(self):
        argv = ["benchmark.py", "linuxArm64", "--variant", "release", "--gc-heap-mib"]
        probe = ["--gc-probe", __file__]
        for args in (["1", "4", "8"], ["2", "1", "3"] + probe, ["0", "1", "1"] + probe, ["1", "2", "257"] + probe):
            with patch("sys.argv", argv + args), patch("test_soak.sys.platform", "linux"), \
                    patch("test_soak.os.access", return_value=True), \
                    patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
                with self.assertRaises(ValueError):
                    run_benchmark()
                self.assertIn("--gc-heap-mib", error.call_args.args[0])

    def test_gc_thread_cpu_uses_only_named_threads(self):
        with tempfile.TemporaryDirectory() as directory, patch("test_soak.os.sysconf", return_value=100):
            root = Path(directory)
            for i, name in enumerate(("Main GC thread", "worker)", "GC Timer thread")):
                (root / str(i)).mkdir()
                (root / str(i) / "stat").write_text(f"{i} ({name}) S " + "0 " * 10 + "2 3 999")
            with patch("test_soak.Path", return_value=root):
                self.assertEqual(100, gc_thread_cpu_ms(1))

    def test_gc_timing_rejects_missing_reordered_and_overlapping_epochs(self):
        first = (1, 10, 20, 30, 40)
        for epochs in ([], [first, first], [first, (2, 39, 42, 0, 0)], [(1, 30, 20, 0, 0)],
                       [(1, 10, 30, 20, 40)], [(1, 10, 20, 30, 0)]):
            with self.assertRaises(ValueError):
                gc_summary(epochs, {"read": [(1, 50)]})

    def test_rust_stages_require_a_release_probe_and_rotate(self):
        base = ["benchmark.py", "linuxArm64", "--variant", "release", "--rust-stages"]
        probe = ["--rust-probe", __file__]
        for extra in ([], probe + ["--variant", "debug"], probe + ["--storage", "all"],
                      probe + ["--workers", "33"], probe + ["--event-loop-probe", __file__]):
            with patch("sys.argv", base + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError):
                with self.assertRaises(ValueError):
                    run_benchmark()
        with patch("sys.argv", base + probe + ["--rounds", "2"]), patch("benchmark.measure", return_value={}) as run:
            with patch("sys.stdout", new=io.StringIO()):
                run_benchmark()
        self.assertEqual([call.kwargs["backend"] for call in run.call_args_list],
                         ["native", "rust-io", "rust-rpc", "rust-io", "rust-rpc", "native"])

    def test_event_probe_rejects_mixed_diagnostics_and_excess_clients(self):
        argv = ["benchmark.py", "linuxArm64", "--variant", "release", "--event-loop-probe", __file__]
        for extra in (["--socket-timing"], ["--workers", "33"], ["--storage", "redis"]):
            with patch("sys.argv", argv + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError):
                with self.assertRaises(ValueError):
                    run_benchmark()

    def test_event_loop_baseline_requires_a_distinct_probe_and_rotates(self):
        argv = ["benchmark.py", "linuxArm64", "--variant", "release", "--event-loop-baseline", __file__]
        for extra in ([], ["--event-loop-probe", __file__]):
            with patch("sys.argv", argv + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError):
                with self.assertRaises(ValueError):
                    run_benchmark()
        baseline = Path(__file__).resolve()
        probe = baseline.with_name("benchmark.py")
        with patch("sys.argv", argv + ["--event-loop-probe", str(probe), "--rounds", "2"]), \
                patch("benchmark.measure", return_value={}) as measure, patch("sys.stdout", new=io.StringIO()):
            run_benchmark()
        pair = [("event-loop-baseline", baseline), ("event-loop", probe)]
        self.assertEqual([(call.kwargs["backend"], call.kwargs["executable"]) for call in measure.call_args_list],
                         pair + pair[::-1])

    def test_event_loop_soak_requires_an_isolated_short_release_run(self):
        argv = ["test_soak.py", "linuxArm64", "--variant", "release", "--hours", "0.001",
                "--event-loop-probe", __file__]
        for extra in (["--hours", "1"], ["--workers", "33"], ["--storage", "redis"], ["--variant", "debug"],
                      ["--profile-locks"], ["--executable", __file__]):
            with patch("sys.argv", argv + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
                with self.assertRaises(ValueError):
                    run_soak()
                self.assertIn("--event-loop-probe", error.call_args.args[0])

    def test_commit_window_rejects_long_or_non_postgres_runs(self):
        argv = ["test_soak.py", "linuxArm64", "--profile-commit-window"]
        for extra in (["--storage", "memory", "--hours", "0.001"], ["--storage", "postgres", "--hours", "1"]):
            with patch("sys.argv", argv + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError):
                with self.assertRaises(ValueError):
                    run_soak()

    def test_commit_window_requires_one_timestamp_per_write(self):
        self.assertEqual({"samples": 5, "p50_us": 30, "p95_us": 72, "p99_us": 80},
                         profile_commit_window(Mock(return_value="5|5|1|30|72|80\n"), 5))
        for result in ("4|4|1|2|3|4", "5|4|1|2|3|4", "5|5|-1|2|3|4", "0|0||||"):
            with self.assertRaises(RuntimeError):
                profile_commit_window(Mock(return_value=result), 5)

    def test_profile_lock_samples_count_waiting_sessions_and_reject_partial_records(self):
        lines = ["watch header\n", "profile=0,0,0\n", "profile=3,1,1\n", "profile=2,1,0\n"]
        self.assertEqual(dict(snapshots=3, active_updates=5, transactionid=2, tuple=1),
                         profile_lock_summary(lines))
        for invalid in ("profile=1,1,1\n", "profile=3,1", "profile=private\n"):
            with self.assertRaises(ValueError):
                profile_lock_summary([invalid])
        with self.assertRaises(RuntimeError):
            profile_lock_summary([])

    def test_diagnostic_probes_cannot_accidentally_run_a_day_or_mix_observers(self):
        base = ["test_soak.py", "linuxArm64", "--storage", "postgres", "--variant", "release"]
        for flags in (["--profile-locks"], ["--gc-probe", "/bin/sh"],
                      ["--hours", "0.001", "--gc-probe", "/bin/sh", "--profile-locks"]):
            with patch("sys.platform", "linux"), patch("sys.argv", base + flags), \
                    patch.object(argparse.ArgumentParser, "error", side_effect=ValueError), \
                    patch("test_soak.run_scenarios") as run:
                with self.assertRaises(ValueError):
                    run_soak()
                run.assert_not_called()

    def test_scheduler_snapshot_requires_complete_thread_counters(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for name in ("1", "2"):
                (root / name).mkdir()
                (root / name / "schedstat").write_text("100 25 3\n")
            self.assertEqual(dict(threads=2, cpu_ns=200, runqueue_ns=50, timeslices=6),
                             scheduler_snapshot(root))
            for invalid in ("1 2", "100 -1 2", "100 private 2"):
                (root / "2" / "schedstat").write_text(invalid)
                self.assertIsNone(scheduler_snapshot(root))
            (root / "2" / "schedstat").write_text("100 25 3")
            (root / "3").mkdir()
            self.assertIsNone(scheduler_snapshot(root))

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

    def test_streamed_soak_retains_only_two_complete_snapshots_and_scans_intermediate_logs(self):
        ready = b'{"timestamp":0,"event":"server.ready","port":9000}\n'
        rpc = b'{"timestamp":1,"event":"rpc.completed","rpc_total":1}\n'
        final = b'{"timestamp":2,"event":"rpc.completed","rpc_total":2}\n'
        retained = io.BytesIO()
        stream_snapshots(io.BytesIO(ready + rpc * 1000 + final), retained, [], None)
        self.assertEqual(ready + final, retained.getvalue())
        for secret in (b"private", b"f" * 64):
            with self.assertRaisesRegex(AssertionError, "Private data"):
                stream_snapshots(io.BytesIO(ready + secret + b"\n" + final), io.BytesIO(), ["private"], ACCOUNT_SECRET)
        with self.assertRaisesRegex(AssertionError, "Incomplete backend log"):
            stream_snapshots(io.BytesIO(ready + rpc + final[:-3]), io.BytesIO(), [], None)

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
                    account.state.renew_at = 0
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
                account.state.renew_at = 0
                for _ in range(2):
                    with self.assertRaises((RuntimeError, TimeoutError)), account.authorization(5678):
                        self.fail("Invalid session was published")
                self.assertEqual(3, rpc.call_count)
                self.assertEqual(0, account.refreshes)

    def test_process_workers_share_credentials_and_one_bounded_reservoir(self):
        context = multiprocessing.get_context("spawn")
        session = {"userId": "a", "accessToken": "a" * 64, "refreshToken": "b" * 64}
        with patch("test_soak.account_rpc", side_effect=[True, session]):
            account = SoakAccount(1234, 0, context=context)
        # The parent deadline must already be due in both newly spawned processes.
        account.state.renew_at = workload_time()
        samples = Samples(limit=3, context=context)
        barrier = context.Barrier(2, timeout=10)
        workers = [context.Process(target=record_pair, args=(account, samples, barrier)) for _ in range(2)]
        for child in workers:
            child.start()
        try:
            for child in workers:
                child.join(15)
                self.assertEqual(0, child.exitcode)
        finally:
            for child in workers:
                if child.is_alive():
                    child.terminate()
                child.join()
        count, values = samples.snapshot()
        self.assertEqual((4, 3, 0), (count, len(values), account.state.active))
        self.assertEqual(1, account.refreshes)
        with account.authorization(1234) as header:
            self.assertEqual("Bearer " + "c" * 64, header)
        self.assertEqual({0.5, 1.5}, set(values))

    def test_memory_soak_rejects_postgres_idempotency_schema(self):
        argv = ["test_soak.py", "linuxArm64", "--storage", "memory", "--idempotency-schema", "014"]
        with patch("sys.argv", argv), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
            with self.assertRaises(ValueError):
                run_soak()
            error.assert_called_once_with("--idempotency-schema requires PostgreSQL storage")

    def test_combined_rename_requires_transaction_reuse(self):
        argv = ["test_soak.py", "linuxArm64", "--storage", "postgres", "--combine-profile-rename"]
        with patch("sys.argv", argv), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
            with self.assertRaises(ValueError):
                run_soak()
            error.assert_called_once_with("--combine-profile-rename requires --reuse-profile-transaction")

    def test_prepared_profile_transaction_requires_session_reuse(self):
        argv = ["test_soak.py", "linuxArm64", "--storage", "postgres", "--prepare-profile-transaction"]
        for extra in ([], ["--combine-profile-rename"]):
            with patch("sys.argv", argv + extra), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
                with self.assertRaises(ValueError):
                    run_soak()
                self.assertIn("--prepare-profile-transaction", error.call_args.args[0])

    def test_profile_transaction_reuse_requires_the_audited_postgres_schema(self):
        for storage, schema in (("memory", "014"), ("postgres", "009")):
            argv = ["test_soak.py", "linuxArm64", "--storage", storage, "--idempotency-schema", schema,
                    "--reuse-profile-transaction"]
            with patch("sys.argv", argv), patch.object(argparse.ArgumentParser, "error", side_effect=ValueError) as error:
                with self.assertRaises(ValueError):
                    run_soak()
                error.assert_called_once_with("--reuse-profile-transaction requires PostgreSQL storage with schema 014")
        options = argparse.Namespace(gc_trigger_percent=None, pool_size=None, malloc_arenas=None)
        self.assertEqual({}, backend_settings(options))
        options.rust_workers = 2
        self.assertEqual({"KOTANDEM_RUST_WORKERS": "2"}, backend_settings(options))
        options.rust_workers = None
        options.reuse_profile_transaction = True
        self.assertEqual({"KOTANDEM_PG_REUSE_PROFILE_TRANSACTION": "true"}, backend_settings(options))
        options.prepare_profile_transaction = True
        options.combine_profile_rename = True
        settings = backend_settings(options)
        self.assertEqual("true", settings["KOTANDEM_PG_PREPARE_PROFILE_TRANSACTION"])
        self.assertEqual("true", settings["KOTANDEM_PG_COMBINE_PROFILE_RENAME"])

    def test_cpu_isolation_rejects_overlap_and_restores_original_mask(self):
        options = argparse.Namespace(target="linuxArm64", processes=True, service_cpus=[0, 1], client_cpus=[1],
                                     gc_trigger_percent=None, pool_size=None, malloc_arenas=None)
        allowed = {0, 1, 2}

        def replace_mask(pid, cpus):
            self.assertEqual(0, pid)
            allowed.clear()
            allowed.update(cpus)

        parser = argparse.ArgumentParser()
        with patch("test_soak.os.sched_getaffinity", side_effect=lambda pid: allowed.copy(), create=True), \
                patch("test_soak.os.sched_setaffinity", side_effect=replace_mask, create=True), \
                patch.object(parser, "error", side_effect=ValueError):
            for cpus in ([1], [3], None):
                options.client_cpus = cpus
                with self.assertRaises(ValueError):
                    check_backend_options(parser, options)
            options.client_cpus = [2]
            check_backend_options(parser, options)
            with self.assertRaises(RuntimeError), service_affinity(options):
                self.assertEqual({0, 1}, allowed)
                raise RuntimeError("workload failed")
            self.assertEqual({0, 1, 2}, allowed)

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

    @patch("test_soak.sys.platform", "linux")
    @patch("test_soak._linux_connection_count", return_value=0)
    @patch("test_soak._linux_fd_count", return_value=3)
    def test_linux_thread_count_shares_rss_sample(self, _fds, _connections):
        for count, expected in (("17", 17), ("0", None), ("-1", None), ("unknown", None), ("", None)):
            with patch("test_soak._read_text", return_value=f"VmRSS: 42 kB\nThreads: {count}\n") as read:
                sample = sample_process(11)
                read.assert_called_once_with("/proc/11/status")
                self.assertEqual(42, sample["rss_kib"]["value"])
                self.assertEqual({"value": expected, "source": "procfs"} if expected else None, sample["threads"])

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
            clock.clock_gettime.side_effect = [0.1, 0.25, 1.5, 1.55, 1.75]
            starts = pair_starts(1, 2, 4, 0, 2)
            self.assertEqual(3, len(list(starts)))
            self.assertEqual(2, clock.sleep.call_count)
            self.assertAlmostEqual(0.15, clock.sleep.call_args_list[0].args[0])
            self.assertAlmostEqual(0.20, clock.sleep.call_args_list[1].args[0])
        with patch("test_soak.time") as clock:
            clock.clock_gettime.side_effect = [0, 0.5]
            self.assertEqual([], list(pair_starts(1, 2, 4, 0, 0.5)))

    def run_timed_soak(self, seconds, rate=1):
        args = ["test_soak.py", "linuxArm64", "--storage", "memory", "--workers", "1",
                "--hours", str(seconds / 3600), "--pairs-per-second", str(rate)]
        with patch("sys.argv", args), patch("test_soak.time") as clock, patch("test_soak.finish") as finish, \
                patch("test_soak.running_backend") as backend, patch("test_soak.http.client.HTTPConnection") as http:
            def advance(seconds):
                clock.clock_gettime.return_value += seconds

            clock.clock_gettime.return_value = 0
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
                     [dict(self.rows[0], service_cpus=[0], client_cpus=[1])] + self.rows[1:],
                     [dict(self.rows[0], pool_size=4)] + self.rows[1:],
                     [dict(self.rows[0], rust_workers=2)] + self.rows[1:],
                     [dict(self.rows[0], gc_trigger_percent=51)] + self.rows[1:],
                     [dict(self.rows[0], malloc_arenas=2)] + self.rows[1:],
                     [dict(self.rows[0], rss_after_kib=None)] + self.rows[1:],
                     [dict(self.rows[0], p99_ms=float("nan"))] + self.rows[1:]):
            with self.assertRaises(ValueError):
                assess(rows, "baseline")


if __name__ == "__main__":
    unittest.main()
