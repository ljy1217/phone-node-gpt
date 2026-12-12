#!/usr/bin/env bash
set -euo pipefail

MODULE_DIR="$(cd "$(dirname "$0")" && pwd)"
WORKSPACE_ROOT="$(cd "$MODULE_DIR/../../../../" && pwd)"
M2="${M2_REPOSITORY:-$WORKSPACE_ROOT/work/local-m2}"
BASELINE_ROOT="${1:-$(cd "$MODULE_DIR/../../../기준판/모바일1" && pwd)}"
TRIALS="${2:-3}"
OUT="$MODULE_DIR/build/cli-classes"

if [[ ! -d "$BASELINE_ROOT/core/src/main/kotlin" || ! -f "$BASELINE_ROOT/test-vectors/ethereum/mainnet-light-client-period-1929.json" ]]; then
  echo "baseline root not found: $BASELINE_ROOT" >&2
  exit 2
fi

COMPILER_CP="$(find "$M2" -type f -name '*.jar' -print | paste -sd: -)"
RUNTIME_CP="$OUT:$COMPILER_CP"
rm -rf "$OUT"
mkdir -p "$OUT" "$MODULE_DIR/results"

mapfile -t SOURCES < <(
  find "$BASELINE_ROOT/core/src/main/kotlin" -type f -name '*.kt' -print
  printf '%s\n' \
    "$BASELINE_ROOT/adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumLightClient.kt" \
    "$BASELINE_ROOT/adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumBeaconApi.kt" \
    "$BASELINE_ROOT/adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumSyncCommittee.kt" \
    "$MODULE_DIR/../api/src/main/kotlin/mobile1/lab/ExperimentApi.kt" \
    "$MODULE_DIR/src/main/kotlin/ethereum/Worker2EthereumExperiment.kt"
)

java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$RUNTIME_CP" -d "$OUT" "${SOURCES[@]}"

cd "$MODULE_DIR"
java -cp "$RUNTIME_CP" ethereum.Worker2EthereumExperimentKt "$BASELINE_ROOT" "$TRIALS"
