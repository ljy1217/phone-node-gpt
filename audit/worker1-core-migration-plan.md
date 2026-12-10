# 모바일1 core 계약 통합·점진 이행 계획

범위: core 공통 계약과 Android의 신규 `MobileVerifier` 실행 경로 및 legacy `VerificationEngine` 실행 경로 사이의 점진 이행만 다룬다. 이 문서는 기준 ZIP/작업본 코드의 설계 검토이며 구현은 하지 않았다.

## 체인별 현재 계약 적합 판정

| 체인 | 현재 구현과 연결 | 신규 `ChainPlugin` 계약 적합 | 판정·제한 |
|---|---|---|---|
| Bitcoin PoW | `BitcoinLiveAdapter`는 legacy `core.ChainAdapter`; Android `BitcoinAdapterBridge`가 reflection으로 이를 legacy `VerificationEngine`에 전달 (`BitcoinLiveAdapter.kt:101-105`, `android/.../BitcoinConfig.kt:135-165`). | 미적합 | 기존 부품은 HTTPS 여러 출처, 크기 상한, PoW/header 검증을 갖지만 `ChainPlugin`/`EvidenceWorkflowPlugin` 구현은 없다. 결과가 새 core의 `VerifiedCheckpointUpdate`/`VerifiedRunRecord` 경로를 통과하지 않는다. 또한 현재 adapter/verifier는 고정된 config/`TrustSnapshot.checkpoint` anchor를 기준으로 증거를 평가한다 (`BitcoinLiveAdapter.kt:14-24,301-309`). Android 새 core가 plugin에 `current` checkpoint 값은 전달하지만(`MobileRuntime.kt:490-496`), 그 값만으로 그 지점까지의 과거 검증 이력이나 Bitcoin retarget context의 provenance가 증명되지는 않는다. 운영자 그룹 registry도 없다. 새 registry에 등록하면 안 된다. |
| Ethereum | `EthereumMobilePlugin`은 `EvidenceWorkflowPlugin`; bootstrap/updates/finality를 `EvidenceExchange`에 연결하고 기존 `EthereumLiveLightClient` 검증 결과로 candidate를 만든다 (`EthereumMobilePlugin.kt:9-11,34-98`). Android 기본 registry가 등록한다 (`MobileNodeController.kt:68-80`). | 형식상 적합, 배포 경로 미완성 | staged exchange 및 core byte/request ledger 경계에 연결된다. 그러나 plugin이 2개 configured operator + 2개 configured network group을 요구하는데 import는 전부 `USER_DECLARED`로 강등되고(`NodeProfileStore.kt:65-73`), 이를 검증된 registry claim으로 제공하는 경로는 없다. 그래서 기본 프로필 경로에서 실제 실행 불가. 사용자 입력만으로 신뢰 승격 금지. |
| Solana Alpenglow | `SolanaAlpenglowAdapter`는 legacy `ChainAdapter`, `SolanaAlpenglowEvidenceVerifier`는 legacy `EvidenceVerifier` (`SolanaAlpenglowAdapter.kt:287-297,496-505`). | 미적합 | 새 runtime 플러그인이 없다. 해당 어댑터는 인증서/랭크맵 수신과 이전 엔진의 `TrustSnapshot`을 전제로 하며 report reason은 `TRUST_LEVEL_MULTI_SOURCE_COMPARISON_ONLY`이다 (`338`). Alpenglow 합의 증거의 신뢰 앵커·위원회 provenance·candidate 흐름을 새 계약으로 명세하고 독립 검증하기 전까지 VERIFIED로 연결하지 않는다. |

## 안전한 최소 이행 원칙

1. **결과 상태/저장 쓰기 권한은 한 경로만 가진다.** 전환 관찰 단계의 shadow 실행은 네트워크 호출·검증 결과를 비교하더라도 checkpoint, signed journal, 사용자 표시 상태를 변경하지 않는다. 같은 시간대에 legacy와 새 worker를 중복 예약하지 않는다.
2. **체인별 한 번에 하나씩 cut-over한다.** 첫 단계로 이미 신규 contract를 구현한 Ethereum의 실행 가능성·출처 카탈로그를 닫고, 다음 Bitcoin, 마지막 Solana Alpenglow 순으로 진행한다. 각 체인의 중단/rollback은 실행 경로 선택만 되돌리고 저장 checkpoint는 과거로 쓰지 않는다.
3. **기존 record는 신뢰 앵커로 자동 변환하지 않는다.** legacy signed record를 새 `VerifiedRunRecord`로 재포장하지 않는다. 신규 경로의 최초 `TrustAnchor`/current checkpoint는 사용자가 별도로 확인하거나 릴리스가 서명한 체인별 anchor로 시작하고, 새 검증으로 forward update를 얻는다.
4. **current의 lineage를 자동으로 가정하지 않는다.** `MobileVerifier`는 plugin에 anchor와 current 값을 전달하지만, current의 과거 검증 기록/서명된 lineage를 자동 전달하지 않는다. 신규 current는 `VerifiedCheckpointUpdate`로 한 번 갱신된 값이거나, 첫 실행에서는 anchor와 동일해야 한다.
5. **미지원은 명시적으로 UNAVAILABLE이다.** plugin이 없거나 trust/policy 충족 불가인 상태를 VERIFIED, “정상”, 성공 횟수로 표시하지 않는다.

## 파일·인터페이스 단위 최소 이행 단계

### 단계 0 — 단일 readiness 판단 및 출처 신뢰 계약

**대상:** `core/MobileRuntime.kt`의 `SourceIdentity`/`IdentityAssurance`/`SourcePolicy`; Android `MobileProviderRegistry`, `MobileRuntimeBindings`, `MobileNodeController`, `NodeProfileStore`, `StatusActivity`.

- `CONFIGURED_REGISTRY`를 단순 import field나 사용자가 입력한 operator/network label로 설정하지 않는다. provenance가 검증되는 앱 내 registry 또는 서명 검증된 release catalog에서 source ID, HTTPS origin, operator group, network group, validity/version을 함께 resolve한다.
- profile에 담긴 route가 catalog origin과 일치하는지 실행 직전 고정하고, redirects/host escape는 transport에서 거부한다. operator/network 독립성은 카탈로그 검토 근거로 표현한다. 출처가 주소 두 개라는 사실만으로 운영자 독립성을 추정하지 않는다.
- 시작 버튼 enable 상태와 `MobileNodeController.start`의 판단을 같은 `ReadinessDecision` 결과로 사용한다. 현재 화면은 plugin/transport/사용자 anchor만 보지만 controller는 추가 source policy를 검사한다.
- 기본 registry가 비었을 때 임의로 Ethereum+transport를 즉석 구성하는 fallback은 제거 또는 명시된 production registry를 주입한다. 빈 registry는 unsupported로 유지한다.

**선행 조건:** 운영자와 network group을 식별할 검토 가능한 source catalog 및 업데이트/폐기 방식.

**필수 시험:** imported profile은 항상 `USER_DECLARED`; JSON에 `CONFIGURED_REGISTRY`를 직접 적거나 operator ID를 위조해도 policy를 못 넘음; catalog에 없는 host, route origin mismatch, 만료 catalog, 중복 operator/network, 동일 operator의 서로 다른 호스트가 차단; UI readiness == controller decision; plugin 미등록은 UNAVAILABLE.

### 단계 1 — Ethereum 단일 신규 경로 활성화

**대상:** `EthereumMobilePlugin`, `EthereumLiveLightClient`, `MobileProviderRegistry`/`MobileRuntimeBindings`, Android profile import/store 및 controller/worker.

- Ethereum plugin은 이미 `EvidenceWorkflowPlugin`이다. 우선 plugin 코드를 새로 만들기보다 단계 0 catalog/profile provisioning을 통해 valid 두 출처를 안전하게 공급하고, 사용자 선택 anchor root/period가 `TrustAnchor` 및 current checkpoint로 일관되게 보존되는지 검증한다.
- `MobileRuntimeBindings`의 기본 registry에 `EthereumMobilePlugin`을 둘 경우 source policy 충족 가능한 catalog가 함께 준비되어야 한다. 불가능하면 등록을 보여 주더라도 start는 명시적 UNAVAILABLE로 처리한다.
- 신규 실행을 활성화할 때 legacy `EthereumAdapterBridge`와 `EthereumCheckpointStore`는 그 profile의 active writer가 되지 않도록 profile 실행 경로 단위로 배타 관리한다. 신규 `RecordStore`/`NodeProfileStore.advance`만 checkpoint를 쓴다.
- 구형 Ethereum checkpoint를 신규 current로 그대로 복사하지 않는다. 사용자 검토 anchor를 정하고 첫 신규 run이 root/finality/BLS/source policy를 다시 검증해야 한다.

**필수 시험:** 기존 adapter의 실제 3 update 검증 유지; staged mock HTTP의 bootstrap→updates→finality 정상; 증거 변조/서명 threshold/fork-domain/source mismatch/429 retry는 미검증 또는 mismatch; configured source policy 미달이면 proofStatus=VERIFIED여도 final status != VERIFIED; registry catalog에 없는 imported sources 실행 불가; record write와 checkpoint advance crash/reboot 복구; legacy와 신규 work 중복 enqueue 차단.

### 단계 2 — Bitcoin PoW adapter를 새 Evidence 계약에 연결

**대상:** `adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinLiveAdapter.kt`; 새 `BitcoinMobilePlugin` (신규 chain adapter 파일); `EvidenceExchange`; Android registry. 단계 1이 고정되어야 시작.

- 검증 알고리즘을 재작성하지 말고, 현재 multi-source header 증거 추출/검증을 caller-supplied request/response 경계로 분리한다. 기존 `ChainAdapter` wrapper는 regression 용으로 유지할 수 있지만 신규 path plugin이 직접 `java.net` 호출하지 않는다.
- Bitcoin의 height/hash trust checkpoint를 `ChainCheckpoint`로 맵핑하고 anchor의 proof context에 network/confirmation assumptions를 명시·검증한다. confirmations, retarget window, max headers, data cap은 per-run budget과 일치시킨다.
- Core가 plugin에 `current` checkpoint를 전달하는 것과 그 `current`가 과거 검증으로 획득되었음을 증명하는 것은 별개다. 첫 신규 profile은 `current == anchor`만 허용한다. 이후 current 전진은 core-issued update token과 signed `VerifiedRunRecord`가 있어야 한다. 아무 record 없는 profile에 `anchor.position < current.position`을 넣어 start하는 경우 거부한다. `proofContext` import만으로 provenance가 인증되지 않는다.
- 현재 Bitcoin legacy verifier는 `TrustSnapshot.checkpoint`와 evidence의 anchor metadata를 일치시킨 뒤 anchor부터 연속 헤더를 검증한다. 새 plugin은 고정 legacy anchor와 직전 verified current를 혼동하지 말아야 한다. 오래된 고정 anchor부터 매번 재생하면 누적 거리가 `maxHeadersPerRun`(최대 2016)을 넘어 진행이 막힐 수 있고, 고정 anchor를 직전 current로 그냥 바꾸면 과거 검증 관계와 retarget context가 손실된다. plugin은 직전 current의 hash/height와 필요한 retarget context를 검증된 lineage로 받아 다음 구간만 연속 검증해야 한다.
- plugin은 두 개 출처의 canonical operation만 `EvidenceExchange`로 호출한다. 응답 host/operator provenance는 단계 0 catalog에서 resolve한다. legacy 결과 record를 새 record로 포장하지 않는다.
- 한 체인에서 active writer를 새 path로 전환하기 전에 legacy/new same fixture shadow comparison을 실행한다. shadow path는 새 record/checkpoint를 저장하지 않는다.

**필수 시험:** 기존 Bitcoin PoW 및 real vector 시험 유지; checkpoint header부터 target까지 proof-of-work/retarget/chain continuity 확인; 두 source mismatch, source 하나 실패, retry/body cap/redirect/host escape, max header count 경계; 동일 fixture의 legacy/new 결과 일치; anchor 불일치와 rollback 차단; staged transport ledger와 실제 byte count 일치. 두 실행 이상(anchor→A, A→B)에서 B가 A를 parent로 잇고 header·difficulty·retarget context가 맞을 때만 통과; 구간 누락/가짜 current/변경 context/재사용된 legacy record는 거부; 재기동 뒤 signed A record와 profile current 불일치면 UNAVAILABLE. 첫 실행은 기존 수집 데이터로 대조하고, 후속 run의 요청 수/바이트가 전체 anchor부터 재다운로드하는 방식으로 증가하지 않는지 확인한다. 아무 record가 없는 `current > anchor` import는 거부한다.

### 단계 3 — Solana Alpenglow는 contract 전환 전에 증거 신뢰 설계 승인

**대상:** `adapters/solana-alpenglow/SolanaAlpenglowAdapter.kt`, 그 evidence verifier 및 관련 rank-map/certificate providers; 신규 plugin은 승인 후에만 추가.

- 현재 legacy verifier에 새 wrapper만 씌우지 않는다. 먼저 finalized point와 trust snapshot/committee rank map 사이의 cryptographic commitment, source 역할, certificate 종류별 규격·threshold, 사용자 anchor 검증 방식을 새 `TrustAnchor`/`ChainCheckpoint`에 대응시킨 문서를 작성한다.
- 기존 `refreshTrust`가 외부 rank map을 받아 trust snapshot을 만드는 동작을 신규 경로에서 무비판적으로 신뢰하지 않는다. rank map이 checkpoint에 의해 인증되지 않거나 source provenance가 보장되지 않으면 결과는 UNVERIFIED다.
- upstream Alpenglow 규격 및 증거 형식 검증이 끝나기 전 `SolanaAlpenglowPlugin` 등록, UI `VERIFIED`, 새 checkpoint 저장을 금지한다. `solana-compatible` legacy 경로도 Alpenglow 지원으로 간주하지 않는다.

**필수 시험:** 실제 수집 인증서와 rank map vector; 위원회/지분 commitment 변조, signer/bitmap/signature 변조, threshold 경계, 잘못된 certificate kind, cluster/slot/index mismatch, source disagreement; trust anchor/root mismatch; Alpenglow spec version/domain mismatch; 모의 HTTP 재시도·응답 상한. 동작 근거가 정리되기 전에는 해당 시험을 통과 선언하지 않고 “미실시/미지원”으로 기록한다.

### 단계 4 — Android 실행 coordinator와 legacy 경로의 체인별 절체

**대상:** `NodeWorker`, `MobileNodeController`, `StatusActivity`의 enqueue/상태, legacy Bitcoin/Ethereum branches, `RecordStore`/checkpoint store.

- worker 입력에 명시된 runtime generation/chain profile ID만 사용해 한 실행 경로를 선택한다. `NodeWorker`가 동일 입력에서 신규 profile 경로와 legacy preferences 경로를 fallback하지 않도록 한다.
- migration은 chain별로 feature gate를 둔다: `UNSUPPORTED → SHADOW (비쓰기) → CANARY (신규 단일 writer) → ACTIVE`. 각 단계의 성공률만으로 자동 신뢰승격하지 않는다. cryptographic acceptance와 source policy가 둘 다 pass해야 전진한다.
- 절체 시점에 기존 상태/로그를 읽기 전용으로 보존한다. 동일 checkpoint를 두 store에 양방향 복사하지 않는다. 장애 rollback은 이전 실행 경로 선택 가능성을 남기되, 이미 검증된 높은 checkpoint를 낮추지 않는다.
- WorkManager unique work key는 체인/profile당 단일 active 작업을 보장한다. 변경 전 실행 취소/완료를 확인하고 이전 periodic task를 정리한다. OS 지연/실행 누락은 상태에 별도로 기록한다.

**필수 시험:** legacy work와 runtime work 동시 enqueue 차단; process 죽음/취소/재시작; profile 교체, worker 중첩, 네트워크/배터리 제약; record saved 후 profile advance 전 강제 종료; 중복 후보 재실행; 이전 checkpoint rollback 거부; 이전 경로 결과가 신규 status/persistence에 섞이지 않음; unsupported plugin이 성공 UI/측정값을 만들지 않음.

## 금지할 거짓 신뢰승격

- `USER_DECLARED → CONFIGURED_REGISTRY` 자동 변환 금지. 사용자가 화면에서 “확인”을 누른 것은 trust anchor 확인 의사이지, endpoint operator identity의 증명이 아니다.
- 서로 다른 URL/도메인을 서로 다른 operator/network라고 간주하지 않는다. DNS/사업자/인프라 독립성에 대한 검토 가능한 catalog 없으면 그룹 수는 충족되지 않는다.
- legacy `AttestationRecord`의 `VERIFIED` 문자열, 과거 블록 높이, RPC list hash, 알림 표시를 신규 `VerifiedRunRecord`로 재포장하지 않는다. 새 core token만 checkpoint를 advance한다.
- 네트워크 fetch 성공, 두 응답 동일, 위원회 서명 수가 많다는 사실만으로 proof verification을 생략하거나 `VERIFIED`를 주지 않는다.
- shadow 실행 결과를 실적/일일 검증 횟수에 넣지 않는다. 중복 실행을 두 번의 정상 검증으로 셈하지 않는다.
- “Alpenglow”라는 이름이나 Solana-compatible adapter를 최신 Solana 합의 검증으로 표시하지 않는다. 해당 contract 구현과 protocol proof가 독립 확인되기 전 미지원으로 표시한다.
- OS가 작업을 예약했다는 사실을 실제 검증 실행·지연 기준 충족으로 보고하지 않는다.

