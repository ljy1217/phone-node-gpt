import unittest

from scheduler_experiment import (
    DeferTrace,
    Profile,
    build_workload,
    run_experiment,
    run_strategy,
    HORIZON_MINUTES,
)


class Worker4SchedulerTests(unittest.TestCase):
    def test_run_has_baseline_and_three_candidates_and_no_battery_claim(self):
        report = run_experiment()
        self.assertEqual(4, len(report["results"]))
        self.assertEqual("EXPERIMENT_ONLY_UNTIL_ANDROID_AND_DEVICE_COMPARISON",
                         report["interpretation"]["adoption_status"])
        self.assertFalse(report["scenario"]["battery_energy_measured"])
        self.assertFalse(report["scenario"]["android_workmanager_used"])

    def test_same_workload_outcomes_bytes_and_attempts_for_all_schedulers(self):
        report = run_experiment(failure_seed=33, hash_rounds=2)
        baseline = report["results"][0]
        for result in report["results"]:
            self.assertTrue(result["same_verification_outcomes_as_baseline"])
            self.assertTrue(result["same_verification_ids_as_baseline"])
            self.assertTrue(result["same_network_bytes_as_baseline"])
            self.assertEqual(baseline["verification_attempts"], result["verification_attempts"])
            self.assertEqual(baseline["verified_results"], result["verified_results"])

    def test_seed_produces_deterministic_failures(self):
        profiles = (Profile("a"), Profile("b", phase_minutes=5))
        first = build_workload(profiles, 60, DeferTrace(), 9)
        second = build_workload(profiles, 60, DeferTrace(), 9)
        self.assertEqual(first, second)
        self.assertTrue(any(not item.expected_pass for item in first))

    def test_each_strategy_preserves_proof_attempt_count(self):
        profiles = (Profile("bitcoin"), Profile("ethereum", phase_minutes=5), Profile("solana", phase_minutes=10))
        work = build_workload(profiles, 120, DeferTrace(), 17)
        for strategy, window in (("per-profile-periodic", 1), ("fixed-window-batch", 15),
                                 ("deadline-greedy-batch", 15), ("deadline-first-batch", 15)):
            result = run_strategy(strategy, work, profiles, window, rounds=1)
            self.assertEqual(len(work), result["verification_attempts"])
            self.assertEqual(len(work), sum(result["per_profile_attempts"].values()))

    def test_unaligned_freshness_schedule_is_reported_failed_when_trace_exceeds_limit(self):
        profiles = (Profile("a", interval_minutes=15),)
        work = build_workload(profiles, HORIZON_MINUTES, DeferTrace((30,)), 17)
        result = run_strategy("per-profile-periodic", work, profiles, 15, rounds=1,
                              freshness_late_limit=15, freshness_gap_limit=25)
        self.assertFalse(result["freshness_pass"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
