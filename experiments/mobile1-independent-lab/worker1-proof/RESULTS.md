# Worker 1 — raw experiment record

## Input and claimed operation count

- Read-only input: baseline's preserved Bitcoin mainnet vector, heights 836640–838662, 2,023 headers / 161,840 bytes. SHA-256 of vector and index are recorded in `results/vector-sha256.txt`.
- Source inspection confirms the production `BitcoinPowVerifier.verify` calls `BitcoinHeader.fromBytes` once per header (2,023 SHA-256d), then `checkProofOfWork` once per header (2,023 SHA-256d). At the retarget boundary it reparses the supplied period-start header and calls PoW on that header again (2 extra SHA-256d). Total: **4,048**.
- The three candidates parse/hash each header once and reuse the parsed hash for PoW, reusing the period-start parse already present in the header set: **2,023** SHA-256d. No checks were removed: checkpoint, links, target/difficulty, PoW, retarget and accumulated work remain checked.

## Same-condition benchmark

Command: `java -cp "$OUT:$STDLIB" mobile1.lab.worker1.Worker1ProofCliKt "$BASE" 20 none "$LAB/worker1-proof/results/worker1-main-20.csv"` after the direct Kotlin compile listed below. Each technique gets one unmeasured warmup pass, then 20 checks. Wall time, current-thread CPU time and sampled heap increase are measured over the same 20-check window. The parallel implementation's CPU is blank because current-thread CPU excludes its worker threads.

| Technique | accepted | SHA-256d ops | wall total (ns) | caller CPU total (ns) | sampled heap increase (bytes) |
|---|---:|---:|---:|---:|---:|
| Existing verifier | 20/20 | 80,960 | 1,105,668,724 | 1,052,689,621 | 164,176,480 |
| Parsed hash reuse | 20/20 | 40,460 | 947,231,468 | 928,461,244 | 35,050,136 |
| Digest/output buffer reuse | 20/20 | 40,460 | 655,655,589 | 642,760,574 | 108,003,328 |
| Bounded parallel hash | 20/20 | 40,460 | 367,606,952 | unavailable | 168,635,904 |

All four produced the same valid-result digest (`fceee79b…70743f20`). The operation count is exactly halved. On this JVM run, buffer reuse and parallel execution had lower wall time; the heap sample varied and is not exact allocation accounting. The parallel method had the largest sampled heap increase in this run. These figures are host-JVM observations, not Android performance or energy results.

## Rejection and state scenarios

`results/worker1-scenarios.csv` records each implementation's accepted/rejected count and output digest for the intact vector, changed checkpoint hash, mutated header, missing interior header, reorg/fork splice, and two contiguous restart batches. Outcomes matched across all four methods. Summary: intact 4/4 accepted; each tamper/mutation/missing/reorg case 4/4 rejected; both restart batches 4/4 accepted. This tests detection of a fork splice; it is not a full live Bitcoin reorganization/fork-choice simulation.

`results/worker1-tamper-5.csv` records five repetitions of the changed-checkpoint negative case (all 4 implementations reject all 5). No network was used. Fixture bytes are local test inputs, not downloaded network bytes.

## Commands and limits

Direct Kotlin 2.0.21 compile succeeded (warning is from untouched baseline `BitcoinHeader.kt`):

```sh
M2="$PWD/work/local-m2"
COMPILER_CP=$(find "$M2" -name '*.jar' -print | paste -sd:)
STDLIB="$M2/org/jetbrains/kotlin/kotlin-stdlib/2.0.21/kotlin-stdlib-2.0.21.jar"
BASE="$PWD/mobile1-work-next/기준판/모바일1"
LAB="$PWD/mobile1-work-next/experiments/mobile1-independent-lab"
OUT="$LAB/worker1-proof/build/classes-manual"
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$STDLIB" -d "$OUT" \
  "$LAB/api/src/main/kotlin/mobile1/lab/ExperimentApi.kt" \
  "$BASE/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinHeader.kt" \
  "$LAB/worker1-proof/src/main/kotlin/mobile1/lab/worker1/BitcoinHeaderHashExperiment.kt" \
  "$LAB/worker1-proof/src/main/kotlin/mobile1/lab/worker1/Worker1ProofCli.kt" \
  "$LAB/worker1-proof/src/main/kotlin/mobile1/lab/worker1/Worker1ProofSelfTest.kt"
java -cp "$OUT:$STDLIB" mobile1.lab.worker1.Worker1ProofSelfTestKt "$BASE" "$LAB/worker1-proof/results/worker1-scenarios.csv"
```

Observed: `WORKER1_SELF_TESTS_PASSED valid=4/4 checkpoint-tamper=4/4 mutated=4/4 missing=4/4 reorg-splice=4/4 restart-batches=8/8`. The Gradle test task was not run in this update; the environment has no installed Gradle, and its wrapper requires unavailable distribution download. `gcc` exists, but no C implementation/comparison was performed; no Rust toolchain was found. Android API 26 and physical-phone tests, battery, thermal, live network, and full fork-choice tests remain unrun. Heap is a 1 ms process-wide JVM used-heap sample relative to start, not precise allocation; CPU is caller-thread only. No production code was integrated.
