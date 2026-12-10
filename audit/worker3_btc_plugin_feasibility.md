# Bitcoin MobileRuntime plugin feasibility decision

## Decision

**Do not add the wrapper yet.** A narrow one-run adapter bridge is mechanically possible inside `bitcoin-pow`, but it cannot safely implement the required repeatable checkpoint progression under the present `ChainPlugin` / `EvidenceWorkflowPlugin` contracts without assuming that the caller-supplied current checkpoint is already trusted. Since that trust is not established by the plugin contract or evidence, implementing it as `VERIFIED` would overstate what was proved. No source or test files were changed, and no tests were run.

## Code evidence

1. Bitcoin's verifier binds every `WorkHeaders` proof to one exact checkpoint: [`BitcoinLiveAdapter.kt`](../모바일1/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinLiveAdapter.kt) 296–310 parses the evidence metadata and requires `TrustSnapshot.checkpoint == (metadata.anchorHeight, metadata.anchorHash)`. Adapter config itself fixes that metadata anchor (lines 14–35, 163–181). This is a useful trust rule and must remain intact.
2. The mobile core accepts a caller-provided `TrustAnchor` and `current`. Before execution, `MobileVerifier` compares only the chain-specific ordering (`MobileRuntime.kt` 439–443): it rejects `current < anchor`, incomparable checkpoints, and a conflicting block id only when at the same height. `EvidenceWorkflowPlugin` receives both values but no core-issued proof that a higher `current` came from a prior verified record (`MobileRuntime.kt` 282–302).
3. At final acceptance, core issues `VerifiedCheckpointUpdate` and `VerifiedRunRecord` only after plugin proof assessment and source policy succeed (`MobileRuntime.kt` 515–560). There is no matching API in this contract for a plugin to require or verify that the *next call's* `current` is this core-issued update. `ChainCheckpoint.proofContext` is opaque bytes (`MobileRuntime.kt` 22–44), with no standard authenticated-update parser or verifier.
4. If the wrapper constructs its Bitcoin adapter at `current`, and passes current as the custom verifier's `TrustSnapshot.checkpoint`, it would be treating the caller's unproven current hash as the PoW anchor. If it instead always starts at immutable `TrustAnchor.checkpoint`, it can safely verify from that initial anchor, but the current adapter limits each run to at most 2016 headers (`BitcoinLiveAdapter.kt` 18–20, 33–35, 121–123); when the tip is more than that far ahead, it cannot create a catch-up proof in one run. Advancing the anchor without an authenticated checkpoint-transition contract would be unsafe.
5. The source identity is also declarative. Core says `CONFIGURED_REGISTRY` is a configuration claim, not cryptographic proof (`MobileRuntime.kt` 180–201), and source policy counts these caller-provided operator/network labels (`MobileRuntime.kt` 522–537). The Bitcoin adapter independently requires distinct HTTPS hosts and a 2-source value quorum (`BitcoinLiveAdapter.kt` 26–35, 111–132, 239–247), but it cannot prove that the two hosts have independent operators. The plugin cannot make stronger operator claims from hostnames alone.

## What could be implemented safely now

A **non-advancing prototype** could run only when `current == anchor.checkpoint`, use the anchor checkpoint as the Bitcoin adapter and evidence verifier checkpoint, and return an assessment without claiming support for subsequent runs. This would demonstrate the HTTP/Core seam, but it would not complete incremental operation or provide a useful persistent mobile light client. The current assignment asks for an experimental plugin only when trust/evidence completeness can be guaranteed; this restricted prototype therefore was not added.

## Contract needed before a real wrapper

Choose and implement one shared path (outside this task's allowed module scope):

- Make each successful checkpoint update a new trust anchor, with a core-validated transition from the previous anchor; or
- Define and verify a chain-specific authenticated checkpoint context in `ChainCheckpoint.proofContext` / `TrustAnchor.payload`, backed by a core-issued `VerifiedRunRecord` and app persistence that cannot substitute an arbitrary hash; and
- Define an explicit configured source registry or trusted operator identity policy. A caller-supplied `operatorId` label alone must not be reported as cryptographic operator independence.

The Bitcoin adapter should then be constructed from the authenticated rolling checkpoint, retain its existing proof-of-work, accumulated-work, retarget, confirmation-depth, 2-host quorum, byte-cap, and retry checks, and have the plugin translate bounded `EvidenceExchange` calls into the existing transport without bypassing the run ledger.

## Required tests after the contract exists

1. Mock transport through `MobileVerifier` verifies an actual stored mainnet header fixture from a pinned anchor; returns a core-issued update and record.
2. Second run accepts only the prior core-issued checkpoint context; hand-crafted higher height/hash, changed block id, replayed/rolled-back record, wrong anchor payload, and forked header are rejected or unavailable.
3. Two distinct configured providers agree and meet the explicit identity policy; one provider, same host under two ids, same operator group, different tip/hash, and one unreachable source never produce `VERIFIED`.
4. Existing 2016-header and retarget boundary handling remains enforced. Retry response bodies, errors, request payloads, and transport attempts count against the combined run budget; cap, deadline, cancellation, 429/503 1·2·4 retry, redirects, and response-size tests pass end-to-end.
5. Test the documented real-vector source/height provenance. The fixture checkpoint `836640` must not be silently conflated with the Android default checkpoint `978000`.

## Files and execution

- Modified source/tests: none.
- Report added: `audit/worker3_btc_plugin_feasibility.md`.
- Commands/tests: static read of `core/MobileRuntime.kt` and Bitcoin adapter/verifier; Gradle tests not run because implementation was intentionally blocked at the trust contract, not because of a build failure.
