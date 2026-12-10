# Worker 1 — Bitcoin proof computation experiment

This is an isolated experiment module. It does not change the production adapter or any shared code. It compares the preserved `BitcoinPowVerifier` with three candidate hash paths against the exact 2,023-header Bitcoin mainnet vector from the immutable baseline. The checkpoint and retarget context come from that same vector set.

## Variants

| ID | Method | Expected SHA-256d evaluations per run |
| --- | --- | ---: |
| `existing-verifier` | Existing parse + proof-of-work rehash path | 4,048 |
| `reuse-parsed-hash` | Retain parsed header digest for PoW comparison | 2,023 |
| `reuse-digest-buffer` | Parse and hash with per-thread reusable `MessageDigest` and output buffers | 2,023 |
| `bounded-parallel-hash` | At most four hash workers; preserve header order and validate links/difficulty sequentially | 2,023 |

All four methods verify the same checkpoint, contiguous links, proof of work, retarget, and accumulated chain work. Every successful run emits the same canonical digest over total chain work, final header hash, and header count. A checkpoint-hash mutation must be rejected by each method. No network calls are made.

## Build and run

From `experiments/mobile1-independent-lab/` after extracting the delivered package:

```sh
./gradlew :worker1-proof:test
./gradlew :worker1-proof:run --args="$(cd ../.. && pwd)/기준판/모바일1 3 none build/results/worker1-proof.csv"
```

The experiment class is `mobile1.lab.worker1.BitcoinHeaderHashExperiment`; it has a public no-argument constructor and is registered as a `MobileExperiment` service provider. Call `compare(ExperimentInput(fixtureRoot = ..., trials = ...))` from the test app or use `runTechnique(techniqueId, input)` to select one variant.

The module uses the active JDK instead of requesting a JDK 8 toolchain. The source uses Android/JVM APIs available at API 26; bytecode compatibility is controlled by the lab's Kotlin compiler configuration.

For app packaging, include the original fixture files byte-for-byte as read-only assets under `fixtures/bitcoin/`, then materialize them into app-private cache and pass that cache directory as `fixtureRoot`. Do not edit the fixture. This experiment only needs the two original files `test-vectors/bitcoin/mainnet-headers-836640-838662.hex` and `test-vectors/bitcoin/index.json`; communication metrics are zero, while the fixture input is 161,840 bytes.

## Measurement limits

The runner performs one unmeasured warmup per technique, then measures `wallTimeNanos` with `System.nanoTime()`. Desktop `cpuTimeNanos` uses current-thread CPU time; bounded parallel CPU is null because worker-thread CPU is omitted. Android reports CPU time only when its runtime exposes `android.os.Debug.threadCpuTimeNanos()`. `peakHeapBytes` is a 1 ms process-wide sampled heap increase from the benchmark's starting heap, not exact allocation accounting. Executable normal/mutation/missing/restart/reorg scenarios are run by `Worker1ProofSelfTestKt`; raw scenario results and 20-trial/5-trial benchmark CSVs are in `results/`. See `RESULTS.md` for exact results and limitations. These local runs do not establish Android device speed, battery use, thermal behavior, or superiority under phone workloads.
