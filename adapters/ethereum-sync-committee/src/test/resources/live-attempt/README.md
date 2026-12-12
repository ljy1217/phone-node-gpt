# Public Beacon API attempt (2026-12-10)

One acquisition run was made against `https://lodestar-mainnet.chainsafe.io` using checkpoint root `0x2c5afaf3f209c2505f0ba69ea54dd4d984a0394d088b870161547e74ef9b9b6a` (period 1931), computed from the preserved period-1931 finalized beacon header.

The `updates?start_period=1931&count=2` response succeeded and is preserved byte-for-byte as `updates.body`. It contains two Fulu updates: signature slots 15818819 and 15834566 (periods 1931 and 1932). SHA-256: `e984e31b94c2dbdc83f9b296d8e5d28f23a35edce89b0a28fadb5e3a5567a246`.

The bootstrap and finality endpoints timed out after five seconds with curl exit 28; no response body was received. Their empty header captures and the raw curl error/status transcript are retained. Thus this capture does **not** provide a complete bootstrap/update/finality bundle and does not prove live `sync()` succeeds.
