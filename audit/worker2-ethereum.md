# 모바일1 새워커2 — 이더리움 정밀 점검

기준: 최신 Library 업로드 `모바일1(2).zip` (2026-12-09), SHA-256 `d204c6173c6fcdc4cd5861cc9475a4e8a83e0fc0780da3d25b0a9d140f829989`. 읽기 전용 점검. 소스는 수정하지 않음.

## 요약 판정

| 항목 | 판정 | 근거 |
|---|---|---|
| 오프라인 BLS 검증 | 부분 완료 | 실제 메인넷 light-client update 3개(1929–1931)에서 BLS aggregate/quorum을 확인하는 시험이 있음. `EthereumSyncCommitteeTest.kt:33–42`; 벡터는 `test-vectors/ethereum/` |
| SSZ/bootstrap·finality 증명 로직 | 구현 있음, 통합 미검증 | bootstrap committee branch, update finality/next-committee branch, BLS domain/fork 및 2/3 quorum 코드가 있음. `EthereumLightClient.kt:256–298` |
| 표준 Beacon API 경로 | 코드 있음 | bootstrap, updates, finality endpoint builder가 구현됨. `EthereumBeaconApi.kt:194–202` |
| 두 출처 root 일치 | 로직 있음, 실제 API 성공 미검증 | bootstrap header/committee 및 최종 finalized root 대조. `EthereumLightClient.kt:156–168, 224–245` |
| 앱 공통 runtime 연결 | 코드 연결은 부분 완료, 실행 불가 상태 | `EthereumMobilePlugin`이 staged EvidenceExchange로 연결되고 Android registry에 등록됨. 그러나 source policy가 CONFIGURED_REGISTRY 그룹 2개를 요구하고, 가져온 프로필은 모두 USER_DECLARED로 강등되므로 현재 UI 프로필은 실행 전 차단됨. 아래 상세 |
| 완전한 end-to-end / 실제 공개 API 검증 | 미완료 | 실제 bootstrap fixture가 없고 plugin `assessWithTransport` 성공 경로의 full mocked test가 없음. 2026-12-09 endpoint probe는 timeout/404만 기록. |
| Android minSdk 26에서 BLS 호환 | 미검증 | dependency는 `bcprov-jdk18on:1.85`; Android `minSdk=26`. Android Gradle/D8 빌드도 시작하지 못해 호환성 확인이 없음. |

## 구현 근거 및 확인 사항

1. `EthereumLightClientConfig`는 32-byte checkpoint root, mainnet genesis validators root 고정, mainnet slot/period 규칙, 최대 응답 총량 20 MiB, 최대 updates 128, 서명 age 제한 8192 slots를 확인한다 (`EthereumLightClient.kt:63–109`). fork schedule은 코드 상 Fulu를 마지막으로 고정한다. 새 fork가 생기면 schedule을 갱신·시험해야 하며, 현재 자료만으로 미래 fork 호환은 보장되지 않는다.
2. `EthereumLiveLightClient.sync`는 두 source에서 checkpoint root를 bootstrap하고 committee/header 일치 및 current-sync-committee Merkle branch를 검사한다 (`EthereumLightClient.kt:152–172, 256–264`). updates를 받아 signature period와 위원회를 고르고, BLS signature, next committee branch, finality branch를 확인한다 (`183–221`). 최종 출처별 finality update는 BLS와 finality branch를 각각 검증한 다음 root가 같은지 대조한다 (`224–245`).
3. 서명 검증은 512-bit participation 중 342 이상, freshness/future slot, signature slot 순서, fork version slot과 genesis validators root 도메인을 검사하고 BLS aggregate verify를 수행한다 (`EthereumLightClient.kt:271–294`). Merkle branch 함수는 generalized-index depth/byte length를 검사한다 (`302–310`).
4. `EthereumMobilePlugin`은 root/slot/period 인코딩을 받아 기존 client를 staged EvidenceExchange로 호출하며, finalized candidate가 current slot보다 앞으로 나와야 VERIFIED assessment를 반환한다 (`EthereumMobilePlugin.kt:34–91`). Android 기본 registry에 Ethereum plugin과 HTTP transport가 등록되지만, 등록만으로 동작 입증은 아니다 (`MobileNodeController.kt:67–79`).
5. 독립 source policy가 최소 2 source뿐 아니라 CONFIGURED_REGISTRY operator/network 그룹도 각각 2개 요구한다 (`EthereumMobilePlugin.kt:12–24`). 사용자 JSON import는 source assurance를 USER_DECLARED로 강등한다 (`NodeProfileStore.kt:65–73`). `MobileNodeController.start`는 required groups가 부족하면 예약 전에 거부한다 (`MobileNodeController.kt:96–106`). 그러므로 현 상태에서 UI로 가져온 profile은 Ethereum live worker를 시작할 수 없다. 실제 trusted registry나 사용자-검증 source onboarding 기능은 이 zip에서 확인되지 않았다.
6. Adapter standalone transport는 HTTPS, redirect 금지, 20 MiB 상한, 429/503 1/2/4초 retry, deadline/cancel을 구현한다 (`EthereumBeaconApi.kt:78–183`). 다만 Android 새 runtime은 `HttpUrlConnectionEvidenceTransport`를 통해 staged bridge에 연결되고, 이 transport 한 호출은 한 번의 HTTP attempt만 실행한다 (`android/.../HttpUrlConnectionEvidenceTransport.kt:17–67`). 새 plugin에서는 `HttpUrlConnectionBeaconTransport`를 직접 사용하지 않는다. 따라서 Android staged runtime 경로의 429/503 retry 재시도 및 전체 retry accounting 연결은 별도로 시험/수정해야 한다. Adapter transport의 retry 시험이 Android runtime retry를 증명하지 않는다.
7. `EthereumMobilePlugin`은 증거 오류를 message가 MISMATCH/CONFLICT를 포함하면 MISMATCH, 나머지는 UNVERIFIED로 매핑한다 (`EthereumMobilePlugin.kt:92–98`). invalid signature/Merkle proof와 network unavailable은 결과 status상 같은 UNVERIFIED로 보일 수 있어, 요구되는 “접속 실패 / 증거 거부 / 검증 보류” 구분은 현재 명시적으로 완성되지 않았다. 이유 문자열은 남지만 UI 및 테스트는 category contract를 확인하지 않는다.

## 시험/데이터 근거

- 실제 벡터: `test-vectors/ethereum/mainnet-light-client-period-1929.json`, `...1930.json`, `...1931.json`; `INDEX.json`은 세 update가 실제 mainnet 수집본이며 bootstrap 응답은 포함하지 않는다고 명시한다.
- 실데이터 시험: 3개 업데이트 BLS/quorum, 위원회 전환, next-committee/finality branch, tampered signature, wrong fork domain, 342/512 threshold, Beacon API updates parser와 URL/transport limits/retry에 대한 개별 시험이 있다. 파일: `adapters/ethereum-sync-committee/src/test/kotlin/ethereum/EthereumSyncCommitteeTest.kt`, `EthereumBeaconApiTest.kt`.
- 부재: `EthereumLiveLightClient.sync` / `EthereumMobilePlugin.assessWithTransport`가 bootstrap→period boundary→finality까지 실제/synthetic response bundle을 소비하는 end-to-end 시험은 없음. 특히 bootstrap raw response fixture 없음. Stored update test가 live stateful sync 전체를 대신하지 않는다.
- `evidence/mobile1-jvm-validation-manual.log`는 101개 JVM test 직접 compile/run 전부 통과를 보고하지만 Gradle task가 아니다. Android app compile, Android tests, APK assembly, device test는 제외.
- `evidence/mobile1-ethereum-live-attempt.log` (2026-12-09)는 Lodestar 등 timeout, PublicNode endpoint 404 후 timeout. 실제 Beacon response 수신 및 검증 성공 기록은 없음.
- `evidence/mobile1-android-gradle-attempt.log`는 Gradle 8.13/8.10.2 다운로드 중 network unreachable, Android SDK android.jar 부재를 기록한다. BLS minSdk 26 호환 역시 확인되지 않았다.

## 이더리움 구현 우선 순서와 합격 시험

1. **실제 bootstrap fixture 확보**: provenance/date/source/root를 기록하고 bootstrap header root가 user-configured checkpoint와 일치하는지, current committee branch tamper가 거부되는지 추가한다. 기존 vectors는 바꾸지 않는다.
2. **full staged integration test**: 두 응답 출처에서 bootstrap → updates로 실제 next committee period를 넘김 → per-source finality update까지 `MobileVerifier` + `EthereumMobilePlugin` 전체 호출. 성공 경로와 no-success token/state mutation을 확인한다.
3. **negative matrix**: bootstrap root mismatch, committee branch 1-bit tamper, next committee/finality branch tamper, BLS signature tamper, 341/512, wrong fork domain, stale/future signature slot, period skip/rollback, same-slot conflicting root, one source 404/timeout, two-source finalized root mismatch. 모두 `VERIFIED` record/update token이 없어야 한다; invalid evidence와 network unavailable은 별도 status/reason category여야 한다.
4. **source trust gate**: registry를 추가할 때 signed/pinned registry artifact, source operator/network group assignment, expiry/revocation/update policy와 bypass tests를 함께 제공한다. URL/사용자 입력 operator string만으로 registry assurance를 부여하지 않는다. registry가 없으면 UI에서 실행 불가를 분명히 표시한다.
5. **Android transport 통합**: 실제 앱이 쓰는 `HttpUrlConnectionEvidenceTransport`로 429/503 1·2·4 retry와 retry body 포함 byte accounting, redirect, oversized declared/streamed response, timeout/cancel을 시험한다. retry cap을 넘으면 UNAVAILABLE/ERROR로 끝나야 한다.
6. **호환성 검증**: `:adapters:ethereum-sync-committee:test`, Android `testDebugUnitTest`, `assembleDebug`를 Gradle로 실행하고 APK를 API 26 emulator/device에서 설치 후 BLS vector 검증을 한다. 이 단계가 끝나기 전 `bcprov-jdk18on:1.85` minSdk 26 호환은 “미확인”으로 남긴다.

## 최종 결론

이더리움은 “실제 update 세 건의 오프라인 BLS 증명 확인 + live client/HTTP/plugin 코드 일부 구현” 상태다. “실시간 Beacon 응답을 Android 공통 엔진에서 독립 검증하고 다음 체크포인트를 안전하게 지속 갱신”은 시험/registry/Android build이 빠져 미완료다. 독립 운영자 출처, full bootstrap/period transition integration, Android retry 경로 및 minSdk 26 호환이 확인되기 전에는 지원 완료나 실시간 검증 성공으로 표시하지 않는 것이 맞다.
