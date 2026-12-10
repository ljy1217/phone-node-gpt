#!/usr/bin/env python3
import re
from pathlib import Path

root = Path(__file__).resolve().parents[1]
production = [root / "core" / "src" / "main", root / "adapters" / "solana-compatible" / "src" / "main"]
pattern = re.compile(r"https?://[A-Za-z0-9.-]+", re.I)
hits = []
for directory in production:
    for path in directory.rglob("*.kt"):
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            for match in pattern.finditer(line):
                hits.append(f"{path.relative_to(root)}:{number}:{match.group(0)}")
forbidden = re.compile(r"solana|ethereum|bitcoin", re.I)
chain_hits = []
for path in (root / "core").rglob("*.kt"):
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if forbidden.search(line):
            chain_hits.append(f"{path.relative_to(root)}:{number}:{line.strip()}")
if hits or chain_hits:
    print("FAIL hard-coded host(s) or chain-specific core name(s):")
    print("\n".join(hits + chain_hits))
    raise SystemExit(1)
print("PASS production Kotlin has no hard-coded HTTP(S) host; core has no chain-specific name")
