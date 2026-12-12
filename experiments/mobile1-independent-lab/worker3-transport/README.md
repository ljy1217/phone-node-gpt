# Worker 3 — transport cost experiment

The module implements the shared `mobile1.lab.MobileExperiment` API and compares four transports over the same stored Ethereum mainnet update response fixtures:

| ID | Method |
| --- | --- |
| `plain-sequential` | Plain JSON, fetch both independent sources sequentially; baseline |
| `gzip-sequential` | Gzip response, fetch both sequentially |
| `plain-parallel` | Plain JSON, two bounded concurrent source requests |
| `staged-sequential` | Validate source A's JSON before fetching source B; both valid source responses are still required |

Every accepted check requires byte-identical canonical JSON from both mock operators. Any mismatch, altered response, stale modeled evidence, or timeout rejects. Simulated 429/503 responses retry once and then return the same fixture. The concurrency bound is fixed at two and does not weaken the two-source quorum.

`BoundedHttpTransport` is the executable Android-compatible HTTP implementation boundary. It accepts an injected `HttpExchangeFactory` (the production factory wraps `HttpURLConnection`; tests inject response mocks), disables redirects, uses explicit connect/read timeouts, enforces compressed-wire and decoded-body caps, and retries only HTTP 429/503 using at most three injected delays (default 1/2/4 seconds). `BeaconEndpointPair` accepts two caller-supplied HTTPS base URLs with distinct hosts and only builds standard Beacon light-client routes. Host separation is checked; independent ownership is a caller configuration claim and is not authenticated by this experiment.

## Important evidence limits

- The deterministic comparison uses mock exchanges; latency is controlled by `ExperimentInput.networkDelayMillis`, and response/request byte totals are mock estimates. A separate public Beacon API attempt was made from the available environment and timed out (HTTP 000, zero response bytes); see `results/live-api-attempt.md`.
- The same three preserved payloads are used in every technique. `outcomeDigest` binds the accept/reject result and canonical fixture SHA-256 sequence, so the module can establish transport-input/outcome equality.
- `proofOperations` is zero: this module does not rerun BLS verification. The preserved Ethereum adapter tests run the production `EthereumSyncCommitteeEvidenceVerifier` on these exact three fixtures. The live `EthereumLiveLightClient.sync` API exists, but calling it fairly requires bootstrap and finality responses absent from this fixture set; synthesizing them would invalidate the comparison.
- CPU time is reported only if the JVM exposes thread CPU metrics; Android can return `null`. Heap high-water is an approximate JVM heap snapshot, not Android process PSS. Neither is a battery measurement.
- The real `HttpURLConnection` exchange is compiled for Java 8 bytecode and uses APIs available on Android API 26, but this environment could not establish an outbound connection; real endpoint behavior, gzip negotiation, and Android device behavior remain unverified.
- Fixture `periodMillis` is used as the modeled evidence age. It is a deterministic freshness test parameter, not the fixture's measured live age.

## Run

From `experiments/mobile1-independent-lab`:

```sh
./gradlew :worker3-transport:test
./gradlew :worker3-transport:run --args="$(cd ../.. && pwd)/기준판/모바일1 1 none build/results 5 1"
```

The CLI writes `build/results/worker3-transport-results.json` and `.csv`. Accepted failure modes are `none`, `timeout`, `429`, `503`, `source-mismatch`, and `tamper`. `429`/`503` are one transient response per source, then success; timeout/mismatch/tamper fail closed. Per-request mock delay is `networkDelayMillis` plus deterministic 0–2 ms jitter derived from `seed`, source, trial, and fixture index.

## Android asset handoff

The experiment app bundles the preserved fixture files under `app/src/main/assets/fixtures/` and copies them to an app-private files directory. The files remain unchanged and are labeled as stored test vectors, not current live evidence. A staged invalid-JSON first response is rejected, and the response bytes already received are included in the simulated counter.
