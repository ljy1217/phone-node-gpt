# Mobile1-3 Worker 3 — live chain/network assessment

## Outcome

The current app has no safe, fully proven public-network verification route for Bitcoin, Ethereum, or current Solana Alpenglow. This work did not register an unsupported chain or change a failing/unavailable result into `VERIFIED`.

- **Bitcoin:** the existing Esplora adapter verifies headers, proof of work, retargets, confirmation depth, and two-source agreement. It remains a separate legacy `ChainAdapter` path. The core mobile profile/plugin contract does not authenticate a rolling Bitcoin checkpoint from the previous `VerifiedRunRecord`, so starting a new run from an unproven higher checkpoint would weaken trust. The existing feasibility finding remains: no safe recurring `ChainPlugin` wrapper yet.
- **Ethereum:** the live Beacon workflow remains Gloas-incomplete per the W2 code review. The current parser/fork table supports through Fulu, not Gloas; labeling Gloas data as Fulu does not make the execution payload proof valid. Ethereum stays unavailable for current mainnet finality until W2 closes fork-specific end-to-end proof support. Existing public Beacon attempts are in `evidence/mobile1-ethereum-live-attempt.log`; none produced a successfully verified update.
- **Solana:** Alpenglow is live on mainnet: Solana's upgrade page reports Agave 4.3 / Alpenglow live, and the Solana explorer lists an Alpenglow mainnet genesis slot. Official pages: <https://solana.com/upgrades> and <https://explorer.solana.com/?network=mainnet>. The stored certificate fixture is useful for offline BLS/bitmap verification, but it is not a safe phone trust root. `refreshTrust()` derives committee members from network rank-map feeds, and host agreement does not prove the committee is canonical or establish independent operators. The app has no `SolanaAlpenglow` MobileRuntime plugin and the legacy Solana-compatible path remains unavailable.

## Changes in the scoped worktree

Only the Alpenglow adapter/network tests changed in this stage:

- `adapters/solana-alpenglow/src/main/kotlin/solana/alpenglow/SolanaAlpenglowAdapter.kt`
  - Requires at least two distinct HTTPS certificate-source hosts.
  - Fetches both finalized pointers before fetching either certificate; pointer slot/block-id disagreement fails as `CERTIFICATE_SOURCE_MISMATCH`. A missing source fails closed; no fallback to one source.
  - Fetches both proof payloads and compares certificate identity and aggregate vote/signature/bitmap data before constructing evidence.
  - Bounds one HTTP request to four attempts and its configured timeout, shares the response byte cap across retry error bodies and success bodies, disables redirects/cache, adjusts socket timeouts as the remaining deadline shrinks, and checks thread interruption. Connection cleanup remains in `finally`.
  - Counts URL/application request data, POST body data, and response bytes across retries against the adapter's `dataLimitBytes`. HTTP headers, TLS framing, and bytes that cannot be returned when a socket fails mid-read are not measured by this application-byte counter.
- `adapters/solana-alpenglow/src/test/kotlin/solana/alpenglow/SolanaAlpenglowAdapterTest.kt`
  - Uses two mock `.invalid` hosts for fixture replay; they are not actual operators/endpoints.
  - Adds pointer mismatch, unavailable second source, proof-payload mismatch, two-host configuration, aggregate retry response-cap, retry-deadline, and cumulative retry accounting cases.
- `evidence/mobile1-3-solana-api-live-attempt.log` records the exact public request attempt.

This hardening does **not** establish the trust root, prove operator independence, create a public Alpenglow proof specification, or register the adapter in Android. The prior mock fixture test can still pass its offline cryptographic case; it must not be reported as live mainnet verification.

Worker 3 did not edit Bitcoin, Ethereum, core, app routing, or the legacy Solana-compatible adapter in this stage. The existing Android `HttpUrlConnectionEvidenceTransport` already provides bounded Beacon GET behavior and remained unchanged here.

## Verification

Direct compile command (Kotlin compiler 2.0.21, JVM target 1.8, cached dependencies):

```sh
cd mobile1-3-work/모바일1-3
JARS=$(find /workspace/scratch/b9b3117aeee5/work/local-m2 -name '*.jar' -printf '%p:' | sed 's/:$//')
CORE=/workspace/scratch/b9b3117aeee5/work/mobile1-baseline-compile
OUT=/tmp/mobile1-3-alpenglow-check
java -cp "$JARS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$CORE:$JARS" -d "$OUT" core/src/main/kotlin/core/*.kt adapters/solana-alpenglow/src/main/kotlin/solana/alpenglow/SolanaAlpenglowAdapter.kt
```

Then the Alpenglow test source was compiled with `-Xfriend-paths=/tmp/mobile1-3-alpenglow-check` and invoked using a local reflection runner against the JUnit Jupiter `@Test` methods and assertions. **15/15 passed**:

1. supplied mainnet fixture cryptographic check through adapter/core
2. two-host tip disagreement
3. second certificate source unavailable
4. certificate aggregate payload disagreement
5. two distinct certificate hosts required
6. slot/block-id/signature/bitmap mutations
7. rank-map disagreement
8. bitmap signer-count mismatch
9. duplicate signer/key handling
10. 80% and 60% threshold boundaries
11. timeout and oversized response rejection
12. total data cap
13. 429/503 retry schedule and exhaustion
14. shared retry response-body cap and cumulative byte accounting
15. retry rejected when delay cannot fit deadline

The real Gradle task was attempted:

```sh
./gradlew :adapters:solana-alpenglow:test --offline
```

It did not start: the wrapper tried downloading Gradle 8.10.2 and failed with `java.net.SocketException: Network is unreachable`. Therefore Gradle/JUnit engine execution, Android compilation, device behavior, and real-network evidence verification remain **unverified**.

## Public-network attempt

The configured Pipe-shaped endpoint request exited 28 after 5 seconds: HTTP `000`, `0` response bytes. Exact command/output: `evidence/mobile1-3-solana-api-live-attempt.log`. No live response or verification result is claimed.

## Remaining blockers

1. Obtain a trusted, user-confirmed Solana committee/checkpoint root and a protocol-defined transition/rollback rule; a pair of matching rank maps is not that root.
2. Identify and authenticate distinct certificate-source operators; distinct hostnames alone are not evidence of independent ownership.
3. Implement and test a MobileRuntime plugin path for Alpenglow from source receipt through local cryptographic proof and durable checkpoint advancement; until then keep Solana unavailable.
4. Complete Ethereum Gloas proof/fork support and live end-to-end fixture handling in W2's scope before enabling the Beacon workflow.
5. Add Bitcoin rolling-checkpoint provenance to the shared core contract before exposing its legacy adapter as a recurring mobile profile.
6. Repeat public API, Android build, and on-device tests in an environment with working network/Gradle access.
