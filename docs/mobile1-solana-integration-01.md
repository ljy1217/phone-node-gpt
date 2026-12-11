# Mobile1 Solana integration 01

Base commit: `5bdd750b3d402051ea188bc0b5d8cb25f5f8e858` (`development/mobile1-integrated-runtime`).

## Added

- Included `adapters:solana-alpenglow` in the Android build and registered its mobile plugin beside Bitcoin and Ethereum.
- Routed Solana certificate GETs and rank-map GET/JSON POST requests through the Android evidence gateway. Requests remain host/path-bound to the selected profile and use the same request, retry, byte, deadline, and cancellation accounting as the other mobile plugins.
- Added a Solana Mainnet profile form for two certificate feeds, two rank-map sources, a manually checked start slot/block ID, and a user-pinned rank-map epoch/hash.
- Added a foreground dashboard readout that polls Android's reported battery percentage and battery temperature every second while the screen is visible. The active verifier already samples battery safety during its running loop. The app's own attributable battery use remains explicitly unmeasured.
- The verification path accepts only the adapter's implemented Alpenglow fast-finalization notarize aggregate. Unsupported slow finality and other certificate kinds remain unverified.

## Trust and readiness

The profile requires a 32-byte Base58 block ID, two distinct certificate-feed hosts, two distinct rank-map hosts, one rank-map source whose address identifies `mainnet-beta`, and a separately obtained 64-character rank-map SHA-256 commitment. The app does not calculate a trustworthy commitment from the same untrusted source it is asked to verify. Users must compare and pin that value through an independent process.

This is a source-code integration branch. It has no APK. The Android Kotlin compile could not run here because the Gradle wrapper attempted to download Gradle 8.13 and the execution environment had no network route to `services.gradle.org`. No device installation, signature check, runtime test, battery measurement, or thermal test has been completed for this revision. WorkManager can still defer a run when Android's conditions are not met; the foreground dashboard's one-second refresh does not make background blockchain verification real-time.
