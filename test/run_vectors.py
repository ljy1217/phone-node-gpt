#!/usr/bin/env python3
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
doc = json.loads((root / "test-vectors" / "stake-vote-vectors.json").read_text(encoding="utf-8"))
passed = 0
for vector in doc["vectors"]:
    members = {m["id"]: m["stake"] for m in vector["members"]}
    signed = set()
    reasons = []
    for vote in vector["votes"]:
        if vote["id"] in signed:
            reasons.append("DUPLICATE_VOTE")
        elif vote["id"] not in members:
            reasons.append("UNTRUSTED_VOTE_ACCOUNT")
        elif not vote["signatureValid"]:
            reasons.append("BAD_SIGNATURE")
        else:
            signed.add(vote["id"])
    signed_stake = sum(members[x] for x in signed)
    total = sum(members.values())
    mismatch = bool(reasons)
    if "pinnedMembers" in vector and vector["members"] != vector["pinnedMembers"]:
        reasons.append("TRUST_SET_MISMATCH")
        mismatch = True
    enough = total > 0 and signed_stake * 3 >= total * 2
    status = "verified" if enough and not mismatch else "mismatch"
    expected = vector["expected"]
    assert status == expected["status"], (vector["id"], status, expected)
    if "signedStake" in expected:
        assert signed_stake == expected["signedStake"], (vector["id"], signed_stake)
        assert total == expected["totalStake"], (vector["id"], total)
    if "reason" in expected:
        assert expected["reason"] in reasons, (vector["id"], reasons)
    print(f"PASS {vector['id']} status={status} signed={signed_stake}/{total}")
    passed += 1
print(f"VECTORS {passed}/{len(doc['vectors'])} PASS")
