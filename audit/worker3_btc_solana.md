# 새워커3 점검: Bitcoin · Solana/Alpenglow

## 범위 및 판정 원칙

기준 ZIP `mobile1-baseline/extracted/모바일1`을 읽기 전용으로 확인했다. 소스·시험은 수정하지 않았다. 여기서 “완료”는 코드 존재가 아니라 앱의 일반 실행 경로에서 요구된 독립 검증이 실제 연결되어 시험된 상태를 뜻한다. ZIP 안 로그와 벡터는 정적 검토 자료이며, 이번 점검에서 Gradle이나 실제 휴대폰/공개망을 실행하지 않았다.

## 요약

| 항목 | 판정 | 근거 |
|---|---|---|
| Bitcoin PoW 및 live 어댑터 | 부분 완료 | 두 HTTPS Esplora 주소, 체크포인트부터의 헤더·PoW·난이도 조정·확정 깊이 확인, 재시도와 바이트 예산 구현. Android에는 구형 브리지로 연결되어 있으나 신규 Mobile Runtime에는 미등록. 실제 휴대폰에서 실행됐는지는 미검증. |
| Bitcoin 실제 데이터 | 부분 완료 | 836640–838662 메인넷 헤더 2023개를 보관하고 수집 근거가 있음. 어댑터 시험은 fixture를 읽고 확인하지만 두 공개 출처에 실제 접속하는 재생 시험은 아님. 앱의 기본 체크포인트(height 978000)와 fixture 시작 체크포인트가 다름. |
| Solana 구형 호환 어댑터 | 미완료(현 Alpenglow 용도) | 앱에서 `SOLANA_COMPAT`는 실행 전 “현재 Alpenglow 체인은 확인 불가”로 반환한다. 구형 Solana 부품을 Alpenglow 검증으로 세면 안 됨. |
| Solana Alpenglow JVM 부품 | 부분 완료 | 실제 mainnet certificate 및 두 rank-map fixture로 BLS 서명·bitmap·stake threshold를 JVM에서 검사하는 코드/시험이 있다. Android 앱/신규 런타임 연결은 없다. 다운로드된 rank map은 두 호스트 대조일 뿐 체인 상태 증명이 아니며, 사용자 승인 checkpoint가 신뢰 시작점으로 고정된 흐름도 확인되지 않았다. |
| 실시간 공개망·Android 기기 결과 | 미검증 | 이 점검에서는 실행하지 않음. 저장된 시험 벡터·로그를 실제망/기기 성공으로 간주하지 않는다. |

## Bitcoin 근거

- [`BitcoinLiveAdapter.kt`](../../mobile1-baseline/extracted/모바일1/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinLiveAdapter.kt) 14–46행: HTTPS 2–3개, 호스트 중복 거부, 체크포인트, 한 번에 최대 2016개 헤더, run당 2,000,000바이트, 시간 제한을 검사한다.
- 같은 파일 56–95행: `HttpsURLConnection` 기반, 리다이렉트 비활성화, 길이 및 스트림 응답 상한을 둔다. 111–132행에서 두 곳 이상 tip 및 블록 해시를 대조하고 확인 깊이·회당 진행량을 적용한다. 135–187행은 신뢰 체크포인트 해시, PoW, 연속 헤더, retarget context, 목표 해시를 검사한 뒤 `WorkHeaders` evidence를 만든다. 195–216행은 URL/응답 body를 공용 예산에 더하고 429/503에 1·2·4초 재시도를 적용한다.
- `BitcoinLiveAdapterTest.kt` 11–144행에는 agreement, source disagreement, confirmation, HTTP redirect/status, byte cap, bounded reader, retry, invalid checkpoint 시험이 있다. 이 fixture는 150행과 197–200행에서 실제 헤더 파일을 읽는다. `test-vectors/bitcoin/index.json`은 메인넷 836640–838662, 헤더 2023개, 수집 출처·방법 및 수집일을 설명한다.
- 단, 앱 선택 화면의 Bitcoin 경로는 [`BitcoinConfig.kt`](../../mobile1-baseline/extracted/모바일1/android/app/src/main/java/org/publicphoneverifier/android/BitcoinConfig.kt) 135–166행의 Reflection bridge이며 [`NodeWorker.kt`](../../mobile1-baseline/extracted/모바일1/android/app/src/main/java/org/publicphoneverifier/android/NodeWorker.kt) 57–64행이 이를 호출한다. 구형 수동 경로는 `RunReadiness`/`RunPolicy`에서 충전·Wi-Fi·비종량 네트워크를 요구한다(동일 Android 패키지의 `RunPolicy.kt` 9–10행, `RunReadiness.kt` 10–24행). 반면 신규 profile/runtime 경로는 `MobileRuntimeBindings`가 Ethereum 플러그인만 등록한다: [`MobileNodeController.kt`](../../mobile1-baseline/extracted/모바일1/android/app/src/main/java/org/publicphoneverifier/android/MobileNodeController.kt) 67–79행. 즉 Bitcoin adapter의 JVM 구현은 존재하지만 새 공통 연결 계약과는 아직 별도다.
- 기본 앱 체크포인트는 `BitcoinConfig.kt` 16–29행의 높이 978000이며 시험 벡터는 836640에서 시작한다. 어느 것도 다른 것을 대체한다고 보이면 안 된다. 앱 기본 체크포인트 출처/운영자 신뢰를 사용자에게 설명하고 독립적으로 고정하는 경로도 추가 확인이 필요하다.

## Solana / Alpenglow 근거

- 현재 앱 설정에는 `:solana-compatible`만 포함하고 `:solana-alpenglow`는 포함하지 않는다: [`android/settings.gradle.kts`](../../mobile1-baseline/extracted/모바일1/android/settings.gradle.kts) 12–16행. 앱 Gradle 의존성도 solana-compatible만 포함한다: [`android/app/build.gradle.kts`](../../mobile1-baseline/extracted/모바일1/android/app/build.gradle.kts) 21–29행. 프로젝트 기준 Alpenglow module은 별도 JVM module로, [`adapters/solana-alpenglow/build.gradle.kts`](../../mobile1-baseline/extracted/모바일1/adapters/solana-alpenglow/build.gradle.kts) 5–12행에서 Gson과 BC 1.85를 의존한다. Android 앱과 연결되지 않았고 minSdk 26 Android 환경에서 실제 컴파일/실행된 근거는 없다.
- 앱의 현재 Solana 선택은 [`NodeWorker.kt`](../../mobile1-baseline/extracted/모바일1/android/app/src/main/java/org/publicphoneverifier/android/NodeWorker.kt) 52–54행에서 Alpenglow를 확인 불가로 반환한다. 화면도 `StatusActivity.kt` 349행에서 “Alpenglow 체크포인트 미지원”이라고 표시한다. 이는 명시적 미지원 동작이며 성공으로 세면 안 된다.
- [`SolanaAlpenglowAdapter.kt`](../../mobile1-baseline/extracted/모바일1/adapters/solana-alpenglow/src/main/kotlin/solana/alpenglow/SolanaAlpenglowAdapter.kt) 102–126행은 HTTPS source, expected cluster, 응답/실행 바이트 한도를 설정하고, 31–99행은 제한 응답·redirect 금지·429/503 재시도 transport를 구현한다. 287–355행에서 certificate를 읽고 BLS evidence를 만들며, 412–445행에서는 최소 두 rank-map host의 epoch/stake/rank/key를 대조하고 byte cap을 적용한다. `SolanaAlpenglowEvidenceVerifier` 496–582행은 BLS aggregate signature, vote payload, signer key, stake 비율을 검사한다.
- 그러나 383–430행의 finalized certificate는 성공 가능한 `certificateSources` 중 **첫 하나**에서만 가져온다. rank map은 2곳을 대조하지만 코드 주석 및 evidence warning(338행)은 이를 `multi-source-comparison-only`로 한정한다. 비교는 두 응답이 같다는 뜻이지 어느 응답이 canonical on-chain 상태임을 증명하지 않는다. 시험 trust도 fixture에서 불러온 rankmap으로 `refreshTrust()`를 초기화한다(`SolanaAlpenglowAdapterTest.kt` 20–31행). 고정·사용자 확인 trust anchor 및 rollback 방지 연결이 이 adapter 코드만으로 입증되지는 않는다.
- [`SolanaAlpenglowAdapterTest.kt`](../../mobile1-baseline/extracted/모바일1/adapters/solana-alpenglow/src/test/kotlin/solana/alpenglow/SolanaAlpenglowAdapterTest.kt) 20–31행은 supplied real mainnet certificate/fixture를 core engine에 통과시킨다. 33–60행 변조·rankmap disagreement·bitmap mismatch, 62–79행 중복 signer와 정확한 80/60% 임계값, 81–123행 timeout/oversize/공용 byte cap/retry 시험을 둔다. 세 JSON은 `src/test/resources/vectors/` 아래에 있지만 공개 서비스에서 현재 데이터를 수신하는 시험은 아니다. certificate source quorum, 서로 다른 실제 운영자 검증, checkpoint rollback, 모바일 런타임 경유 시험은 보이지 않는다.

## 공통 확장 계약에서의 간극

- [`core/MobileRuntime.kt`](../../mobile1-baseline/extracted/모바일1/core/src/main/kotlin/core/MobileRuntime.kt) 257–298행은 `ChainPlugin` 및 필요하면 순차 요청용 `EvidenceWorkflowPlugin`을 제공한다. `MobileNodeController.kt` 93–106행은 chain plugin, 출처 수, 설정된 operator/network 그룹 정책을 요구한다. Bitcoin `ChainAdapter`와 Solana Alpenglow `ChainAdapter`는 이 `ChainPlugin` 계약을 구현하지 않으며 Android registry에도 등록되어 있지 않다. 새 adapter wrapper를 추가할 때 이전 reflection/manual 실행과 상태·저장 경로가 중복될 수 있으므로 하나의 실행 계약으로 명시적으로 이행해야 한다.
- SourcePolicy는 operator/network 그룹 숫자를 검사하지만 숫자/그룹 문자열만으로 회사의 독립성을 암호학적으로 보증하지 않는다. 운영자 ID는 검증된 registry 정책에서 나와야 한다. Bitcoin은 별도 source quorum(호스트 2곳)을 이미 자체 검사하지만 그 결과가 MobileRuntime의 `SourceDescriptor` identities와 같다고 단정할 수 없다. Solana는 source 리스트 내부의 호스트 개수와 상위 `SourcePolicy` 그룹 정책 사이의 바인딩이 없다.
- 비용 상한도 계층별로 확인해야 한다. Bitcoin adapter는 요청 URL 바이트와 response bytes를 포함한 2MB 제한이 있지만, Android transport/Worker 재시도·취소·실제 OS 대기와 결합된 한도 시험이 없다. Solana adapter `fetchText`는 response body bytes만 `usedBytes`에 합산하며 URL 및 요청 body는 adapter 예산에 합산하지 않는다(433–444행). 향후 wrapper와 합칠 때 core `RunControl`/`RunBudget`이 모든 시도와 전송 바이트를 셀 수 있는지 확인해야 한다.

## 다음 구현 및 필수 시험

1. Android 앱에 Bitcoin과 Alpenglow를 공통 registry 계약으로 연결하고, 선택 chain별 명시적 plugin·anchor·source config를 넣는다. 미지원·설정 누락·출처 불충분은 `UNAVAILABLE`; 증거 불일치는 `MISMATCH`; 오직 로컬 암호 검증 성공 후에만 `VERIFIED`여야 한다. 구형 경로와 새 경로가 다른 결과/체크포인트를 쓰지 않게 단일 실행 경로를 정한다.
2. Bitcoin: adapter→MobileVerifier end-to-end fixture, 고정 checkpoint에서 앞/뒤 rollback 및 fork, 두 source host와 operator identity 정책 바인딩, 실제 수집된 헤더에 대한 검증, 단일 출처/서로 다른 값/retarget 경계, retry 포함 통합 bytes cap, deadline·cancel 시험을 추가한다.
3. Alpenglow: 앱/API 호환 컴파일(minSdk 26), evidence wrapper 및 사용자 확인 trust anchor; finalized certificate를 독립적으로 대조하거나 단일 출처면 정책상 명시적으로 거부/유보; canonical rank map의 신뢰·epoch 전환·rollback 규칙을 정한다. 실제 공개 데이터 fixture로 MobileVerifier 경유 정상/변조, wrong cluster, 잘못된 BLS payload/signature/bitmap, 80/60% 미달, rankmap source disagreement, response/retry byte-budget 시험을 둔다.
4. Android 통합 시험은 unplugged/화면 꺼짐/네트워크 전환/OS 지연/재부팅·중단 복구를 기록한다. 실제 폰의 공개망 24시간·72시간·7일 측정은 별도의 **미실시** 항목으로 유지한다. 이 점검에서는 Gradle, 공개 API 호출, Android 기기 실행을 하지 않았다.

## 추가 확인: Bitcoin 공통 MobileVerifier wrapper의 trust 경계

Bitcoin 전용 wrapper feasibility를 후속 검토한 결과, 현 계약으로 **안전한 반복 실행 wrapper는 구현하지 않는 것이 맞다**. Bitcoin verifier는 `BitcoinLiveAdapter.kt` 296–310행에서 evidence의 metadata anchor가 `TrustSnapshot.checkpoint`와 정확히 같아야 한다고 강제한다. 반면 core `MobileVerifier`는 `MobileRuntime.kt` 439–443행에서 caller가 준 `current`의 chain/position을 anchor와 비교할 뿐이고, 더 높은 `current`가 이전 core 검증에서 발행한 checkpoint update인지 확인하는 continuity token을 `EvidenceWorkflowPlugin`에 전달하지 않는다(282–302행). Core가 현재 run의 `VerifiedCheckpointUpdate`/`VerifiedRunRecord`를 발행하는 시점은 proof 및 source-policy 통과 이후인 515–560행이다.

따라서 plugin이 `current`에서 새 Bitcoin adapter를 시작하고 verifier에도 그 checkpoint를 넘기면, 증명되지 않은 caller hash를 신뢰 기준으로 둔다. immutable `TrustAnchor.checkpoint`에서 매번 시작하면 기존 adapter의 최대 2016-header/run cap( BitcoinLiveAdapter.kt 18–20, 33–35, 121–123행) 때문에 현재 높이가 기준보다 더 멀리 있는 경우 catch-up이 불가능하다. Anchor를 임의로 진행시키는 구현은 롤백/포크 신뢰를 우회할 수 있어 금지한다. 단일 run·비진행 prototype은 anchor==current일 때만 가능하지만 후속 run 안전성을 보여주지 않아 완성된 공통 wrapper로 제시하지 않았다.

필요한 선행 계약은 core가 검증하는 continuity token/이전 `VerifiedRunRecord` 연계 또는 성공적인 update마다 새 trust anchor를 발행하는 명시적 semantics이다. 이후 시험은 첫 fixture run의 core-issued update, 다음 run에서 해당 token만 허용, 임의의 더 높은 checkpoint·block id·재생/롤백·fork 거부, 2016-header 경계 및 난이도 조정 경계 catch-up을 포함해야 한다. `SourceIdentity.CONFIGURED_REGISTRY`도 core 문서상 caller의 설정 주장일 뿐 독립 운영자 증명이 아니다(`MobileRuntime.kt` 180–201행); 실제 등록 정책/운영자 식별 계약 없이 두 host만으로 operator 독립성을 보고하면 안 된다.

이 후속 검토에서는 bitcoin-pow 소스/시험을 수정하지 않았고, Gradle 시험은 실행하지 않았다. 자세한 결정은 [`worker3_btc_plugin_feasibility.md`](worker3_btc_plugin_feasibility.md)에 기록했다.
