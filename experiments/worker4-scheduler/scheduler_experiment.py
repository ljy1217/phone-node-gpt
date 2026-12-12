"""Isolated Mobile1 scheduler experiment; no Android or chain code is imported.

The experiment compares a per-profile periodic baseline with three coordinator
strategies under identical due-work, deferral, fixture outcome, and byte inputs.
CPU and memory numbers measure this Python simulation and hash workload only;
they are not Android energy or real chain-verification measurements.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass
from hashlib import sha256
from time import perf_counter
import csv
import json
import tracemalloc
from pathlib import Path


SCHEMA_VERSION = 1
HORIZON_MINUTES = 24 * 60
FRESHNESS_LATE_LIMIT_MINUTES = 20
FRESHNESS_GAP_LIMIT_MINUTES = 25
DEFAULT_FAILURE_SEED = 17
DEFAULT_HASH_ROUNDS = 512
DEFAULT_EVIDENCE_BYTES = 65_536


@dataclass(frozen=True)
class Profile:
    profile_id: str
    interval_minutes: int = 15
    phase_minutes: int = 0
    response_bytes: int = DEFAULT_EVIDENCE_BYTES
    run_minutes: int = 1

    def __post_init__(self) -> None:
        if not self.profile_id:
            raise ValueError("PROFILE_ID_REQUIRED")
        if self.interval_minutes < 1 or not 0 <= self.phase_minutes < self.interval_minutes:
            raise ValueError("PROFILE_SCHEDULE_INVALID")
        if self.response_bytes < 0 or self.run_minutes < 0:
            raise ValueError("PROFILE_COST_INVALID")


@dataclass(frozen=True)
class DeferTrace:
    delays_minutes: tuple[int, ...] = (0, 3, 8, 2, 5, 1, 7, 0)

    def delay(self, profile_id: str, occurrence: int) -> int:
        if not self.delays_minutes or any(value < 0 for value in self.delays_minutes):
            raise ValueError("OS_DEFER_TRACE_INVALID")
        profile_offset = sum(profile_id.encode("utf-8")) % len(self.delays_minutes)
        return self.delays_minutes[(occurrence + profile_offset) % len(self.delays_minutes)]


@dataclass(frozen=True)
class WorkItem:
    profile_id: str
    occurrence: int
    due_minute: int
    ready_minute: int
    evidence_bytes: int
    expected_pass: bool

    @property
    def item_id(self) -> str:
        return f"{self.profile_id}:{self.occurrence}"


@dataclass(frozen=True)
class Execution:
    item_id: str
    profile_id: str
    occurrence: int
    due_minute: int
    ready_minute: int
    start_minute: int
    finish_minute: int
    evidence_bytes: int
    expected_pass: bool
    observed_pass: bool
    worker_id: str


def build_workload(profiles: tuple[Profile, ...], horizon_minutes: int,
                   defer: DeferTrace, failure_seed: int) -> tuple[WorkItem, ...]:
    items: list[WorkItem] = []
    for profile in profiles:
        occurrence = 0
        due = profile.phase_minutes
        while due < horizon_minutes:
            failure_key = f"{failure_seed}|{profile.profile_id}|{occurrence}".encode()
            digest = sha256(failure_key).digest()
            expected_pass = digest[0] >= 16  # deterministic 6.25% fixture failure rate
            items.append(WorkItem(
                profile_id=profile.profile_id,
                occurrence=occurrence,
                due_minute=due,
                ready_minute=due + defer.delay(profile.profile_id, occurrence),
                evidence_bytes=profile.response_bytes,
                expected_pass=expected_pass,
            ))
            due += profile.interval_minutes
            occurrence += 1
    return tuple(sorted(items, key=lambda item: (item.due_minute, item.profile_id)))


def _groups(strategy: str, work: tuple[WorkItem, ...], window_minutes: int) -> list[list[WorkItem]]:
    if strategy == "per-profile-periodic":
        return [[item] for item in work]
    if strategy == "fixed-window-batch":
        buckets: dict[int, list[WorkItem]] = {}
        for item in work:
            buckets.setdefault(item.ready_minute // window_minutes, []).append(item)
        return [buckets[key] for key in sorted(buckets)]
    if strategy == "deadline-greedy-batch":
        batches: list[list[WorkItem]] = []
        ordered = sorted(work, key=lambda item: (item.ready_minute, item.due_minute, item.profile_id))
        index = 0
        while index < len(ordered):
            first_ready = ordered[index].ready_minute
            batch: list[WorkItem] = []
            while index < len(ordered) and ordered[index].ready_minute <= first_ready + window_minutes:
                batch.append(ordered[index])
                index += 1
            batches.append(batch)
        return batches
    if strategy == "deadline-first-batch":
        buckets: dict[int, list[WorkItem]] = {}
        for item in work:
            buckets.setdefault(item.due_minute // window_minutes, []).append(item)
        return [sorted(buckets[key], key=lambda item: (item.due_minute, item.profile_id))
                for key in sorted(buckets)]
    raise ValueError(f"UNKNOWN_STRATEGY:{strategy}")


def _cpu_proof_fixture(item: WorkItem, rounds: int) -> bool:
    """Small deterministic hash workload; fixture truth is still mock, not crypto."""
    digest = item.item_id.encode()
    for _ in range(rounds):
        digest = sha256(digest).digest()
    return item.expected_pass


def run_strategy(strategy: str, work: tuple[WorkItem, ...], profiles: tuple[Profile, ...],
                 window_minutes: int, rounds: int,
                 freshness_late_limit: int = FRESHNESS_LATE_LIMIT_MINUTES,
                 freshness_gap_limit: int = FRESHNESS_GAP_LIMIT_MINUTES) -> dict:
    profile_by_id = {profile.profile_id: profile for profile in profiles}
    start_wall = perf_counter()
    tracemalloc.start()
    executions: list[Execution] = []
    batches = _groups(strategy, work, window_minutes)
    for batch_number, batch in enumerate(batches):
        worker_id = f"{strategy}:{batch_number}"
        cursor = max(item.ready_minute for item in batch)
        for item in sorted(batch, key=lambda entry: (entry.due_minute, entry.profile_id)):
            profile = profile_by_id[item.profile_id]
            start = cursor
            finish = start + profile.run_minutes
            observed_pass = _cpu_proof_fixture(item, rounds)
            executions.append(Execution(
                item_id=item.item_id,
                profile_id=item.profile_id,
                occurrence=item.occurrence,
                due_minute=item.due_minute,
                ready_minute=item.ready_minute,
                start_minute=start,
                finish_minute=finish,
                evidence_bytes=item.evidence_bytes,
                expected_pass=item.expected_pass,
                observed_pass=observed_pass,
                worker_id=worker_id,
            ))
            cursor = finish
    current_bytes, peak_bytes = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    wall_seconds = perf_counter() - start_wall

    by_profile: dict[str, list[Execution]] = {profile.profile_id: [] for profile in profiles}
    for execution in executions:
        by_profile[execution.profile_id].append(execution)
    completion_gaps = []
    for items in by_profile.values():
        items.sort(key=lambda item: item.finish_minute)
        if items:
            completion_gaps.append(items[0].finish_minute)
            completion_gaps.extend(right.finish_minute - left.finish_minute
                                   for left, right in zip(items, items[1:]))
            completion_gaps.append(HORIZON_MINUTES - items[-1].finish_minute)

    max_lateness = max((item.finish_minute - item.due_minute for item in executions), default=0)
    max_gap = max(completion_gaps, default=HORIZON_MINUTES)
    correct = sum(item.observed_pass == item.expected_pass for item in executions)
    verified = sum(item.observed_pass for item in executions)
    proof_counts = {profile: len(items) for profile, items in by_profile.items()}
    return {
        "strategy": strategy,
        "worker_invocations": len(batches),
        "verification_attempts": len(executions),
        "verified_results": verified,
        "accuracy_against_fixture": correct / len(executions) if executions else 1.0,
        "per_profile_attempts": proof_counts,
        "network_bytes_fixture": sum(item.evidence_bytes for item in executions),
        "max_lateness_minutes": max_lateness,
        "max_completion_gap_minutes": max_gap,
        "freshness_pass": max_lateness <= freshness_late_limit and max_gap <= freshness_gap_limit,
        "fixture_correct": correct == len(executions),
        "cpu_time_seconds": None,  # populated by run_measured()
        "wall_time_seconds": wall_seconds,
        "peak_memory_bytes": peak_bytes,
        "current_memory_bytes": current_bytes,
        "executions": [asdict(item) for item in executions],
    }


def run_measured(strategy: str, work: tuple[WorkItem, ...], profiles: tuple[Profile, ...],
                 window_minutes: int, rounds: int) -> dict:
    import time
    cpu_start = time.process_time()
    result = run_strategy(strategy, work, profiles, window_minutes, rounds)
    result["cpu_time_seconds"] = time.process_time() - cpu_start
    return result


def run_experiment(failure_seed: int = DEFAULT_FAILURE_SEED,
                   hash_rounds: int = DEFAULT_HASH_ROUNDS) -> dict:
    profiles = (
        Profile("bitcoin", phase_minutes=0),
        Profile("ethereum", phase_minutes=5),
        Profile("solana", phase_minutes=10),
    )
    defer = DeferTrace()
    workload = build_workload(profiles, HORIZON_MINUTES, defer, failure_seed)
    strategies = (
        ("per-profile-periodic", 1),
        ("fixed-window-batch", 15),
        ("deadline-greedy-batch", 15),
        ("deadline-first-batch", 15),
    )
    results = [run_measured(strategy, workload, profiles, window, hash_rounds)
               for strategy, window in strategies]
    reference = results[0]
    reference_map = {item["item_id"]: item["observed_pass"] for item in reference["executions"]}
    for result in results:
        candidate_map = {item["item_id"]: item["observed_pass"] for item in result["executions"]}
        result["same_verification_outcomes_as_baseline"] = candidate_map == reference_map
        result["same_verification_ids_as_baseline"] = candidate_map.keys() == reference_map.keys()
        result["same_network_bytes_as_baseline"] = result["network_bytes_fixture"] == reference["network_bytes_fixture"]
        result["adoption_gate_pass"] = all((
            result["fixture_correct"], result["freshness_pass"],
            result["same_verification_outcomes_as_baseline"],
            result["same_verification_ids_as_baseline"],
            result["same_network_bytes_as_baseline"],
        ))
        result.pop("executions")
    return {
        "schema_version": SCHEMA_VERSION,
        "experiment": "mobile1-worker4-scheduler-comparison",
        "scenario": {
            "horizon_minutes": HORIZON_MINUTES,
            "profiles": [asdict(profile) for profile in profiles],
            "failure_seed": failure_seed,
            "failure_generation": "sha256(seed|profile_id|occurrence), pass if first byte >= 16",
            "os_defer_trace_minutes": list(defer.delays_minutes),
            "freshness_late_limit_minutes": FRESHNESS_LATE_LIMIT_MINUTES,
            "freshness_completion_gap_limit_minutes": FRESHNESS_GAP_LIMIT_MINUTES,
            "fixture_hash_rounds_per_attempt": hash_rounds,
            "fixture_evidence_bytes_per_attempt": DEFAULT_EVIDENCE_BYTES,
            "actual_network_used": False,
            "android_workmanager_used": False,
            "battery_energy_measured": False,
        },
        "results": results,
        "interpretation": {
            "cpu_time_and_memory": "measured for this Python scheduler plus mock SHA-256 workload only",
            "network_bytes": "counted from fixed mock evidence size; no request was sent",
            "worker_invocations": "logical application worker groups, not Android wake locks or JobScheduler wakeups",
            "battery_claim": "none; WorkManager may coalesce independent requests, so invocation reduction is not measured mAh",
            "adoption_status": "EXPERIMENT_ONLY_UNTIL_ANDROID_AND_DEVICE_COMPARISON",
        },
    }


def write_outputs(output_dir: Path, report: dict) -> None:
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "results.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    rows = []
    for result in report["results"]:
        rows.append({key: value for key, value in result.items()})
    with (output_dir / "results.csv").open("w", newline="", encoding="utf-8") as handle:
        fields = list(rows[0].keys()) if rows else []
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        writer.writerows(rows)


if __name__ == "__main__":
    output = Path(__file__).resolve().parent / "raw-results" / "python-model"
    report = run_experiment()
    write_outputs(output, report)
    print(json.dumps({
        "schema_version": report["schema_version"],
        "outputs": [str(output / "results.json"), str(output / "results.csv")],
        "results": [{k: v for k, v in row.items() if k not in ("per_profile_attempts",)}
                    for row in report["results"]],
        "adoption_status": report["interpretation"]["adoption_status"],
    }, indent=2, sort_keys=True))
