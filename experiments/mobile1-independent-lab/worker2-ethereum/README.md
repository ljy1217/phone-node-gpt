# Worker 2: Ethereum proof experiment

## Scope

This is an offline Kotlin/JVM experiment over the preserved mainnet light-client update fixtures for periods 1929, 1930, and 1931. It compares the existing Beacon API parser, SSZ execution-payload branch validation, sync-committee/finality branch verification, quorum check, and BLS verifier with three independent candidates:

1. SHA-256 pair updates without concatenating a 64-byte temporary array.
2. Preallocated Merkle-tree and branch intermediates.
3. Parallel sync-committee public-key roots with preallocated tree/branch buffers.

The existing production parser, SSZ branch function, quorum function, and BLS verifier are invoked reflectively. The CLI compiles the immutable baseline `core` and Ethereum adapter source files in the same Kotlin module so those existing functions are available. No production verifier is copied into this experiment.

The fixture set has no bootstrap response or complete two-source live exchange, so `EthereumLiveLightClient.sync` was not invoked. The three vectors validate offline proof paths only. Android API 26 and BouncyCastle compatibility have not been verified; this suite is **not approved for phone execution** until an Android build and device test succeed.

## Run

From `experiments/mobile1-independent-lab/` after extracting the delivered package:

```sh
./gradlew :worker2-ethereum:run --args="$(cd ../.. && pwd)/기준판/모바일1 3"
```

An optional `./run.sh [baselineRoot] [trials]` direct-compiler helper is for environments with the local Kotlin compiler cache. The Gradle task compiles the baseline core and Ethereum adapter sources plus this suite. It exits nonzero if candidate outcomes differ or a one-byte branch mutation is accepted. It writes raw files under `worker2-ethereum/results/`:

- `ethereum-proof-experiment.json`
- `ethereum-proof-experiment.csv`
- `ethereum-cli.log`

The module also configures `application` with `ethereum.Worker2EthereumExperimentKt`. Gradle and Android tasks were not run in this pass; the successful result below comes from the direct offline CLI compiler and JVM run, not a phone.

## Android fixture integration

`build.gradle.kts` adds the preserved baseline `test-vectors/` folder as the worker module's resource source. Android callers should use `ExperimentInput(fixtureRoot = "classpath:ethereum")`; the suite then loads `ethereum/mainnet-light-client-period-1929.json` through the module classloader. Android packaging of these classpath resources and `META-INF/services/mobile1.lab.MobileExperiment` is not verified.

## Measurement interpretation

For the recorded run, all four techniques returned the same outcome digest, with 36 accepted proof checks and 36 rejected one-byte mutations per technique. The preallocated candidate used fewer hash operations by reusing an execution-payload root across its valid and mutated branch checks; the parallel candidate's lower CPU time did not translate into lower wall time, so parallelization is not recommended from this single run.

`bytesReceived` is the fixture-file byte count per trial, not network traffic. Logical requests and attempts are zero because this is an offline local replay. Production hash-operation counts are derived from the fixed Fulu fixture layout because the production adapter has no hash instrumentation seam; candidate counts are counted from their SHA-256 calls. BLS is checked once per fixture before timed loops, so BLS cost is excluded from the per-technique timing. CPU time is null if JVM thread CPU counters are unavailable. Peak heap is a 2 ms sampled Runtime high-water mark, not exact allocation volume. Freshness, Android runtime cost, battery use, and live-network behavior are not measured.
