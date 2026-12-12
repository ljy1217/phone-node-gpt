# Solana 투표 거래 해석 기준

Agave의 VoteInstruction은 4바이트 little-endian enum discriminant를 사용합니다. 지원 표는 Anza의 공식 `solana-sdk/vote-interface/src/instruction.rs`와 enum discriminant 보존 시험 기준입니다. 최신 소스는 Alpenglow 전환 후 해당 번호를 제거된 형식의 placeholder로 유지하지만, 요청된 거래 이력 형식을 검사하기 위해 아래 wire 번호를 역사적 형식으로 해석합니다. 추가 번호를 추측해 해석하지 않습니다.

| ID | 형식 | root 사용 |
|---:|---|---|
| 2 | Vote | root 없음. `S`가 슬롯 목록에 있을 때 보조 기록만 |
| 6 | VoteSwitch | root 없음. `S`가 슬롯 목록에 있을 때 보조 기록만 |
| 8 | UpdateVoteState | root가 있고 `root >= S`인 경우 지분 인정 |
| 9 | UpdateVoteStateSwitch | root가 있고 `root >= S`인 경우 지분 인정 |
| 12 | CompactUpdateVoteState | compact root가 있고 `root >= S`인 경우 지분 인정 |
| 13 | CompactUpdateVoteStateSwitch | compact root가 있고 `root >= S`인 경우 지분 인정 |
| 14 | TowerSync | root가 있고 `root >= S`인 경우 지분 인정 |
| 15 | TowerSyncSwitch | root가 있고 `root >= S`인 경우 지분 인정 |

Bincode의 벡터와 컴파일된 거래의 길이 값은 Solana short-vec 규칙으로 읽습니다. 컴팩트 투표 갱신은 root, short-vec lockout 개수, varint 슬롯 차이와 confirmation 값, bank hash, 선택적 timestamp 순서로 읽습니다. TowerSync 계열은 switch 증거와 block-id 필드까지 읽습니다. 파서가 길이·태그·남은 바이트 검증을 통과하지 못하면 해당 거래는 지분에서 제외하고 `WARN:` 이유로 기록합니다. 버전 거래 형식과 주소 조회 테이블을 해석할 수 없으면 해당 거래를 제외합니다.

권한은 투표 명령의 두 번째 account가 거래의 required signer에 포함되는지 확인합니다. Ed25519 검증 입력은 서명 직전의 Solana 원본 message 바이트이며, 별도 재직렬화하지 않습니다. rootless `Vote`와 `VoteSwitch`는 보조 정보일 뿐 2/3 지분 합계에는 포함되지 않습니다. 투표에 든 bank hash를 getBlock의 blockhash와 비교하지 않습니다.

## 근거 자료

- [Agave 공식 저장소: release changelog](https://github.com/anza-xyz/agave/blob/master/CHANGELOG.md) — 지원된 Vote/Tower 관련 명령의 목록과 제거 변경 기록
- [Anza 공식 Solana SDK의 VoteInstruction 소스](https://github.com/anza-xyz/solana-sdk/blob/master/vote-interface/src/instruction.rs) — 명령 순서와 제거된 번호의 자리 보존 시험
- [Agave Cargo.toml](https://github.com/anza-xyz/agave/blob/master/Cargo.toml) — Agave가 의존하는 `solana-vote-interface` 공개 crate 버전
- [solana-vote-interface 공개 소스: VoteInstruction](https://docs.rs/solana-vote-interface/latest/src/solana_vote_interface/instruction.rs.html)
- [Agave 공식 문서: 투표 명령 제거 이슈](https://github.com/anza-xyz/agave/issues/2597)
- 실제 wire 데이터 대조: `test-vectors/real/INDEX.json`에 기록된 devnet 원본

이번 devnet 표본은 CompactUpdateVoteState(ID 12)만 관측했습니다. TowerSync ID 14/15의 실제 devnet 원본은 확보하지 못했으므로, 해당 형식을 실제 거래 벡터로 통과시켰다고 주장하지 않습니다.
