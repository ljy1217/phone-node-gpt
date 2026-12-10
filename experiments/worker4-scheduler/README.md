# Worker 4: scheduler comparison

`Worker4SchedulerExperiment` is the module's public `MobileExperiment`. It compares one existing per-profile periodic baseline with three simulated batching policies. Every strategy executes the preserved Bitcoin mainnet header proof verifier once per scheduled check, then applies the same deterministic due times and OS-defer model.

Run from the independent lab root after mapping `:worker4-scheduler` to `../worker4-scheduler` in its settings:

```sh
./gradlew :worker4-scheduler:test :worker4-scheduler:run --args="$(cd ../.. && pwd)/기준판/모바일1 1 3 900000 900000 0 none 17 raw-results"
```

Arguments: `fixtureRoot trials profiles periodMillis maxFreshnessMillis networkDelayMillis failureMode seed outputDirectory`. `fixtureRoot` must contain `test-vectors/bitcoin/mainnet-headers-836640-838662.hex` and `test-vectors/bitcoin/index.json`. Supported proof cases are `none` and `tamper`.

The runner emits raw JSON and CSV. Crypto outcomes and proof operation counts come from the actual verifier. Scheduling deferrals, invocations, evidence bytes, and network load are modeled. The experiment does not measure Android WorkManager wakeups or battery energy and cannot establish a battery improvement.

An isolated API-26+ WorkManager execution probe is in [`android-runtime/`](android-runtime/README.md). It schedules the same real Bitcoin proof workload through WorkManager and captures worker-level measurements. Android SDK, WorkManager artifacts, and a phone were unavailable here, so that probe is uncompiled and unrun; its results must not be represented as Android evidence. The current JVM raw results show modeled invocation groups only, not physical wakeup savings.
