# 모바일1 독립 보안·품질 점검

- 기준: `/workspace/scratch/b9b3117aeee5/mobile1-baseline/extracted/모바일1` (최신 기준 ZIP 추출본)
- 범위: 코드·시험 근거의 읽기 전용 점검. 기준 소스는 수정하지 않음.
- 목적: 오픈 승인 여부를 판단하기 위한 위험과 미검증 항목 기록.
- 판정: 현재 증거만으로는 오픈 승인 불가. 이더리움의 일부 오프라인 증명 검증과 런타임 방어 코드가 있으나, 앱 빌드·실기기·실시간 전체 흐름이 확인되지 않았고 독립 출처와 하드웨어 증명 신뢰가 완결되지 않음.

## 우선순위 findings

### P1 — 안드로이드 앱 자체가 컴파일·시험·APK 제작되지 않아 배포 안전성을 판정할 수 없음

**근거:** `evidence/mobile1-android-gradle-attempt.log`에는 두 Gradle 실행이 wrapper 다운로드 단계에서 `Network is unreachable`로 끝났고, Android app compilation/tests 및 APK assembly는 실행되지 않았다고 적혀 있다. 같은 기록은 Android SDK `android.jar`도 찾지 못했다고 보고한다. `evidence/mobile1-jvm-validation-manual.log`의 101개 통과는 직접 Kotlin/JUnit 실행이며 Android 앱 시험을 제외한다고 명시한다.

**영향:** Kotlin Android API·WorkManager 연결, Manifest 패키징, Android D8/R8 및 APK 산출을 검증하지 못했다. JVM 시험 통과를 앱 빌드 통과나 설치 가능성으로 해석하면 안 된다.

**재현/확인 조건:** 네트워크가 허용된 Android SDK/Gradle 환경에서 `android/` 안의 `./gradlew testDebugUnitTest assembleDebug` 실행. 결과물 APK 설치·실행 및 로그 확인 전까지 미검증.

### P1 — 전체 Ethereum 실시간 흐름의 실제 데이터 검증은 완료되지 않음

**근거:** `test-vectors/ethereum/INDEX.json`은 실제 mainnet updates 1929–1931 세 개를 열거하지만, “verified bootstrap response”가 없고 full live sync를 주장하지 않는다고 명시한다. `evidence/mobile1-ethereum-live-attempt.log`는 Lodestar 등 요청 timeout, PublicNode finality endpoint의 HTTP 404를 기록하고 “실제 Beacon API 응답 데이터 수신 및 검증 미실시”라고 결론낸다. `adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumMobilePlugin.kt:28-32`는 staged workflow만 요구하고 정적 경로는 검증을 반환하지 않는다. `:34-91`에서 실시간 staged 경로를 구성하지만, 완료 경로를 실제 bootstrap에서 시작해 위원회 기간 전환·finality까지 재생하는 통합 fixture가 없다.

**영향:** Ethereum 개별 update BLS 시험은 유효한 부분 증거지만, 앱에서 신뢰 체크포인트→bootstrap→기간 넘김→finality→2개 출처 대조→저장 체크포인트까지 연결된 성공은 입증되지 않았다. 조작 데이터 거부와 source mismatch도 그 통합 플로우에서 검증되지 않음.

**재현/확인 조건:** 실제 공개 Beacon API에서 raw response를 보존한 성공 로그를 남기고, 동일 response들을 모의 transport로 고정 재생해 Android runtime까지 연결해야 한다. 현 증거 상태는 “미실시”로 분류.

### P1 — 키 증명 체인 검증은 루트 고정만 일부 구현됐고, 실제 앱의 키는 외부 신뢰 검증 완료 상태가 아님

**근거:** `android/app/src/main/java/org/publicphoneverifier/android/DeviceSigner.kt:22-33`는 hardware 표시를 로컬 플랫폼 보고로 설명하고 기본 `policyId`를 `UNTRUSTED_POLICY_ID`로 둔다. `:86-117`의 `verifyPersisted`는 로컬 Keystore 공개키 일치, 체인 서명 연결, challenge와 서명은 확인하지만 외부 신뢰 루트/폐기 정책은 적용하지 않는다고 명시한다. `KeyAttestationVerifier.kt:17-49`에는 호출자가 준 trusted root 및 revoked serial 목록을 받는 오프라인 검증기가 있으나, 앱 호출부에서 이를 적용하는 코드는 확인되지 않았다. 그 함수의 `:29-41`은 issuer·서명과 최종 인증서의 정확한 root 일치를 확인하지만 인증서 유효기간, 중간 CA의 BasicConstraints/keyCertSign 등을 검증하지 않는다. `:17-21`의 revocation 입력은 freshness/서명 검증 없이 호출자가 공급한다. 앱 시험 `AndroidModuleTest.kt:193-216`은 ASN.1 challenge/security-level parser만 검사하며 인증서 경로·신뢰 루트·폐기 시나리오를 검사하지 않는다.

**영향:** 현 설계는 기록을 “하드웨어 증명 신뢰 완료”라고 속이지 않는 점은 적절하다. 그러나 외부 검증 완료 배지/인증이 필요한 요구사항은 아직 구현 및 검증되지 않았고, verifier 함수를 단독으로 쓰더라도 PKIX 경로 및 신선한 폐기 정책이 빠진 상태다.

**재현/확인 조건:** 공개 테스트 체인으로 trusted/untrusted root, 만료 인증서, BasicConstraints 위반 중간 인증서, 잘못된 서명, revoked/freshness 실패를 시험하고 실제 앱이 정책 결과를 기록에 연결하는지 확인. 현재는 인증 체인 내보내기와 로컬 키 서명만 확인 가능한 것으로 제한해 표시.

### P1 — 출처 신원·운영자 독립성은 문자열 정책에 의존하며 현재 Ethereum을 실행 가능한 신뢰 프로필로 구성하기 어렵다

**근거:** `EthereumMobilePlugin.kt:12-24`는 성공한 출처 2곳, registry로 확인된 운영자 그룹 2개, registry로 확인된 네트워크 그룹 2개를 요구한다. `NodeProfileStore.kt:65-73`는 가져온 모든 프로필 출처의 assurance를 `USER_DECLARED`로 낮춘다. `MobileNodeController.kt:96-106`은 `CONFIGURED_REGISTRY` 출처가 부족하면 실행을 거부하고, `:38-47`에는 모바일 registry가 기본적으로 빈 상태임을 적는다. 기본 binding은 `MobileRuntimeBindings.kt:67-78`에서 Ethereum plugin과 transport만 설치하며, 검토된 source/operator registry를 주입하지 않는다. `MobileVerifier`는 성공 응답 source IDs와 설정상 assurance/group 문자열을 세어 정책을 적용한다 (`core/src/main/kotlin/core/MobileRuntime.kt:522-537`).

**영향:** 임의 사용자가 가져온 두 URL에 서로 다른 operator/network 이름을 써서 독립 출처로 인정받는 것은 차단되어 있다. 반면 검토된 registry가 앱에 없으면 진입부가 실행을 거부하는 fail-closed 상태다. `CONFIGURED_REGISTRY`를 실제 운영자와 독립 망의 암호학적 증명으로 해석할 수는 없으며, 구성 레이블 자체를 신뢰하게 된다.

**재현/확인 조건:** 서로 다른 라벨을 넣은 가져오기 프로필은 `NodeStartFlowTest.kt:56-70, 90-99`에서 registry policy를 통과하지 못해야 한다(시험이 존재). 오픈 전에 registry 출처가 어떻게 검토·배포·갱신되는지와 두 응답이 정말 별도 운영자인지 확인해야 한다. 그 전에는 “두 독립 사업자” 보장 미검증, 실제 사용 불가로 분류.

### P2 — 증거 전송 취소는 blocking HTTP I/O와 직접 연결되지 않아 취소가 즉시 중단을 보장하지 않음

**근거:** `HttpUrlConnectionEvidenceTransport.kt:31-67`은 요청 전후/읽기 루프에서 `control.checkActive()`를 하지만, 연결 객체에 취소 callback을 등록하지 않는다. `:37-38`의 connect/read timeout은 잔여 deadline으로 제한되며 기본값은 10초/15초 (`:10-15`). 반면 Ethereum의 별도 `HttpUrlConnectionBeaconTransport`는 `EthereumBeaconApi.kt:132-175`에서 `control.onCancel { connection.disconnect() }`를 등록한다. Ethereum adapter가 outer control과 Beacon control을 연결하는 부분 (`EthereumMobilePlugin.kt:67-83`)에는 외부 취소 시 `beaconControl.cancel()`을 호출하는 연결이 보이지 않는다.

**영향:** 코루틴/Worker 취소나 열/배터리 중단 시 현재 blocking 응답 읽기가 즉시 끊긴다고 보장할 수 없다. read timeout까지 네트워크/스레드가 살아 있을 수 있고, 취소의 최악 지연은 설정된 read timeout 수준이다. 응답 크기와 전체 run budget은 별도로 제한되어 있어 무제한 수신 위험으로 판단하진 않는다.

**재현/확인 조건:** 모의 연결에서 헤더 또는 body read를 block한 뒤 RunControl cancel/WorkManager stop을 호출하고 disconnect 시각·반환 시간을 측정. 즉시 disconnect 경로가 확인되지 않으면 취소 latency로 기록.

### P2 — 배터리 저전력 합격 수치가 측정되지 않았고 현재 기록은 추가 소비량을 분리하지 못함

**근거:** `MeasurementJournal.kt:15-22`는 자체 주석으로 기록을 “chain evidence가 아닌 device-only run measurements”라 한다. `:25-39`는 각 실행 앞뒤의 정수 배터리 퍼센트와 온도, 바이트를 저장하고, `:50-64`는 작업별 정수 퍼센트 변화의 합을 표시한다. 이는 비실행 시간의 기준선/동일기기 대조군을 빼지 않으며 정수 퍼센트 반올림으로 작은 차이를 식별하지 못한다. `evidence/mobile1-android-gradle-attempt.log` 및 `docs/배터리측정절차.md`를 보면 실기기 24/72시간/7일 시험은 결과로 제시되어 있지 않다.

**영향:** 앱 화면의 “오늘 배터리 변화 합”을 앱의 추가 배터리 사용률로 읽을 수 없다. 하루 1% 미만 및 0.5% 도전 조건은 미검증이며, 검증 빈도가 충분했는지도 실측 데이터가 없다.

**재현/확인 조건:** 실제 동일 기기에서 앱 미실행 기준기간과 실행기간을 비교하고, 충전/화면/통신/검증 횟수 및 누락을 함께 기록하는 24h→72h→7d 실측. 현 기록은 참고 로그로만 취급.

### P2 — 일반화된 모바일 runtime은 체인별 전부 연결된 상태가 아니며, 주기 실행은 OS가 지연할 수 있음

**근거:** `MobileRuntimeBindings.kt:67-78`의 기본 registry는 Ethereum plugin만 포함한다. `NodeWorker.kt:38-45`는 모바일 runtime 경로를 legacy Bitcoin/Ethereum 경로보다 먼저 실행한다. `StatusActivity.kt:387-395`는 15분 주기 WorkManager를 요청하지만 이는 OS가 허용하는 예약 요청이다. legacy 주기 설정에는 충전·비종량 네트워크 조건이 있으나 (`PeriodicNodeWork.kt:13-20`), 모바일 runtime enqueue는 `CONNECTED` 및 battery-not-low만 요구한다 (`StatusActivity.kt:387-395`).

**영향:** 한 앱이 BTC/ETH/Solana/새 체인을 공통 증거 workflow로 독립 검증한다는 결과는 확인되지 않았다. 화면 꺼짐/Doze 중 매 15분 검증은 보장으로 주장할 수 없다. 네트워크가 종량제여도 모바일 경로가 시작될 수 있다.

**재현/확인 조건:** 지원 체인 전체에 대해 기본 registry와 end-to-end plugin 증거 시험을 확인하고, 실제 기기의 Doze·재부팅·통신 복구 조건에서 실행 빈도·누락 기록을 측정. 현 시점엔 예약 요청과 OS 실제 실행을 구분.

### P2 — 프로필의 체크포인트 보호는 일반 경로의 단조 전진을 막지만, 신뢰 프로필 파일 자체는 서명되지 않음

**근거:** `NodeProfileStore.kt:35-45`는 명시적 확인 후 프로필 생성, 기존 profile overwrite 금지를 시행하고, `:75-84`는 core-issued update token과 forward comparator를 요구한다. `NodeStartFlowTest.kt:166-173`은 같은 API에서 이전 current checkpoint로 덮어쓰기를 거부한다. 다만 profile serialization `NodeProfileStore.kt:173-193`은 체크포인트·trustConfirmed·source 설정을 평문 JSON에 저장하고 별도 MAC/서명이나 monotonic hardware counter를 적용하지 않는다. 앱 Manifest는 Android backup을 끈다 (`android/app/src/main/AndroidManifest.xml:4`).

**영향:** 정상 앱 API와 AtomicFile 사용 중의 일반 롤백은 거부된다. 그러나 기기 root/앱 데이터 변조 또는 과거 프로필 파일 복원 같은 기기 로컬 공격에서 anti-rollback 증명은 없다. 이는 현재 일반 사용자 import 경로가 아닌 로컬 저장소 무결성 한계로 제한해 평가한다.

**재현/확인 조건:** 정상 API 회귀 시험은 존재한다. 앱 데이터 스냅샷 복원/파일 변조를 threat model에 포함한다면 Keystore MAC 또는 외부 검증 가능한 monotonic 상태 설계를 검토하고 복원 시험을 추가.

## 보호 장치와 긍정 근거

- 공통 엔진은 anchor/current chain 일치, trust anchor보다 앞선 checkpoint, 동률 block ID 충돌, candidate rollback을 거부한다: `core/src/main/kotlin/core/MobileRuntime.kt:430-443, 552-560`.
- `VerifiedRunRecord` 발급 전에 실제 plugin assessment가 VERIFIED여야 하며 candidate와 evidence digest가 필요하다 (`MobileRuntime.kt:513-520`). 출처 정책 실패는 최종 VERIFIED를 만들지 않는다 (`:522-537`).
- HTTP는 HTTPS, configured host/path 제한, redirect 비활성화, 선언/stream 바이트 상한을 적용한다: `HttpUrlConnectionEvidenceTransport.kt:21-30, 35-65`. Ethereum Beacon transport는 429/503에 1/2/4초 재시도, redirect 거부, 연결 cancel callback 및 응답 상한을 구현한다: `EthereumBeaconApi.kt:78-80, 96-129, 132-175`.
- 앱 권한은 `INTERNET`, `ACCESS_NETWORK_STATE`만 선언하고 `allowBackup=false`, cleartext off: `android/app/src/main/AndroidManifest.xml:1-5`. 외부 공유는 사용자가 명시적으로 눌러 chooser를 여는 형태: `StatusActivity.kt:410-425`.
- RecordStore는 bounded read, SHA-256, 로컬 키 서명 검사, AtomicFile write/readback, 이전 체크포인트 continuity를 수행한다: `RecordStore.kt:64-85, 138-169, 186-208`. 파일 간 checkpoint 원자성 부재는 주석에 공개되고 (`:15-16`) signed record recovery 경로가 있다 (`:194-196`).
- 시험 소스는 HTTP redirect·response cap·429/503 retry·cancellation/deadline·byte budget을 다루는 Ethereum transport test를 포함한다: `EthereumBeaconApiTest.kt` tests `redirect is rejected and never followed`, `oversized streaming response is stopped at byte limit`, `429 and 503 retry exactly three delay steps before success`, `request cancellation disconnects active connection`, `total byte budget is shared across client requests`.
- Trust-profile 시험은 import 시 embedded operator claim을 낮추고, 사용자 라벨 출처가 registry policy를 통과하지 못하며, checkpoint rollback을 거부하는 사례를 포함한다: `NodeStartFlowTest.kt:56-70, 90-99, 166-173`.

## 시험·증거 신뢰도 요약

| 영역 | 현 증거 | 판정 |
|---|---|---|
| JVM 코어/어댑터 | 수동 직접 compile/JUnit 101 passed (`evidence/mobile1-jvm-validation-manual.log`) | 일부 오프라인 로직 확인. Gradle 결과 아님 |
| Android 앱 | Gradle/SDK 부재로 시험·APK 없음 (`evidence/mobile1-android-gradle-attempt.log`) | 미실시 |
| Ethereum 실제 업데이트 | mainnet update 3건 fixture 및 BLS test 존재 (`EthereumSyncCommitteeTest.kt:33-57`) | 부분 확인 |
| Ethereum bootstrap→period→finality live | bootstrap fixture 없음, 공개 API 시도 실패/404 (`test-vectors/ethereum/INDEX.json`, `mobile1-ethereum-live-attempt.log`) | 미실시 |
| Attestation trust chain | ASN.1 parser 시험만 확인 (`AndroidModuleTest.kt:193-216`) | 체인 신뢰/폐기 검증 미시험 |
| 배터리/열/Doze 실측 | 실기기 결과 부재 | 미실시 |
| 데이터 저장 | JVM/Robolectric 소스 시험에 회귀 사례 있음 | Android에서 실제 앱 실행 미검증 |

## 종합 판정

이 코드베이스는 몇몇 안전한 기본값(검증 실패 시 fail closed, HTTP 상한/redirect 거부, anchor보다 뒤로 가지 않는 정상 경로, 외부 공유는 사용자 선택)을 구현한다. 그러나 현재 가장 큰 미완료는 Android 빌드와 기기 검증 부재, end-to-end Ethereum 실시간 증거 부재, hardware attestation 신뢰루트/폐기 정책의 앱 통합 부재, 배터리 목표 실측 부재다. 따라서 “독립 검증·범용 호환·초저전력”을 모두 만족하거나 공개 출시 준비가 됐다고 판정할 근거가 없다.
