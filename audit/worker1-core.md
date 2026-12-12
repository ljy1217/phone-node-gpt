# 모바일1 공통 엔진·실행 경로 감사

대상은 `mobile1-baseline/extracted/모바일1`에 있는 기준 ZIP이다. 기준 코드는 읽기만 했고 수정하지 않았다. 판정은 코드 존재와 패키지 내 시험 기록에 근거하며, Android/기기 동작은 직접 실행하지 않았다.

## 요약

| 영역 | 판정 | 근거 요약 |
|---|---|---|
| 공통 검증 계약·예산·체크포인트 발급 | 부분 완료 | `MobileVerifier`가 검증 플러그인·전송·출처 정책·한도 검사 후에만 체크포인트 갱신 토큰과 VERIFIED 기록을 발급한다. 범용 SDK/호환성 완료를 뜻하지는 않는다. |
| 새 공통 실행 경로 | 부분 완료 | `MobileProviderRegistry → MobileVerifier → NodeWorker → RecordStore` 경로가 있다. 현재 기본 registry에는 Ethereum만 있고, 사용자 가져오기만으로는 필요한 출처 신뢰 등급을 얻지 못한다. |
| 구형 실행 경로 통합·정리 | 미완료 | 같은 `NodeWorker`에서 프로필 기반 새 경로와 `ChainChoice` 기반 구형 Bitcoin/Ethereum 경로가 분기한다. UI에도 구형 설정과 시험 도구가 남아 있다. |
| 외부 체인 플러그인 계약 | 부분 완료 | 정적 요청과 단계형 `EvidenceWorkflowPlugin` 계약은 있으나 외부 개발자용 안정된 SDK·버전 호환성·인증/적합성 시험 체계는 확인되지 않았다. |
| 체크포인트 및 서명 기록 | 부분 완료 | core 발급 토큰, 서명된 canonical 기록, Android AtomicFile 저장 및 복구 후보 처리가 있다. 기록 파일과 프로필 파일 간 원자적 커밋은 보장되지 않는다. |
| 중복 통신·연산 절감 | 미완료 | 요청·바이트·시간 상한은 있지만 검증 결과 재사용, 요청 합치기, 검증 주기 적응, 중복 증거 캐시가 없다. |
| 실제 통합 검증 | 미검증 | 패키지 로그는 직접 Kotlin/JUnit 101개 성공을 기록하지만 Gradle·Android 앱 시험, 실기기, 공개 API 통합은 제외했다고 명시한다. |

## 구체 근거와 위험

### 1. 공통 검증 엔진 — 부분 완료

- `core/src/main/kotlin/core/MobileRuntime.kt:8-44`는 체인·네트워크 식별자와 불변 체크포인트를 정의한다. 비교 순서는 체인 플러그인 comparator에 위임한다(`65-68`). 임의 문자열 위치를 core가 잘못 비교하지 않는 구조다.
- `70-87`, `89-156`은 실행당 요청·시도·수신/송신 바이트·기한 한도를 둔다. 다만 허용치는 요청 10,000건, 응답 단건 64 MiB, 누적 수신 256 MiB, 최대 24시간까지다(`79-85`). 이는 일반적 안전 상한이지 초저전력 운영 예산으로는 지나치게 크다.
- `180-201`은 출처 ID와 운영자/네트워크 그룹을 저장하되, `CONFIGURED_REGISTRY`가 설정상의 주장일 뿐 암호학적 신원 증명이 아니라고 문서화한다. 독립 운영자 판정에 이 상태만 써서는 안 된다.
- `203-249`의 요청/응답 자료형은 값과 바이트를 복사하고 크기를 제한한다. route-relative operation 검사는 스킴과 `//`, 역슬래시를 차단하지만 canonical URL/path traversal 전부를 core가 보장하지 않는다. 실제 라우트 제한은 전송 계층 책임이다(`251-253`).
- `282-303`은 기존 `ChainPlugin`과 응답 의존형 `EvidenceWorkflowPlugin`/`EvidenceExchange`를 제공한다. 형식 계약은 있으나 신뢰 앵커 payload의 체인별 의미 검증은 플러그인 책임이다(`46-62`).
- `414-571`은 요청을 먼저 기록·예약하고, 응답 출처/한도/바이트 회계를 확인한 다음 플러그인 판정과 출처 정책을 통과해야 VERIFIED를 낸다. 정책을 만족하지 못하면 암호 증명은 통과했어도 전체 상태를 UNVERIFIED로 유지한다(`522-537`). 후퇴 체크포인트는 거부하고, 앞으로 이동할 때만 core 비공개 생성자의 토큰을 발급한다(`552-560`, `325-336`).
- `338-412`의 VERIFIED 기록은 버전 지정 canonical bytes로 직렬화하며 체크포인트의 proof context는 해시로만 포함한다. 기록은 core가 최종 VERIFIED로 승인한 뒤에만 발급된다(`541-550`).
- 작은 구현 정리: `MobileRuntime.kt:513-514`에서 `control.checkActive()`를 연속 두 번 호출한다. 기능 오류 증거는 아니지만 중복 체크를 제거할 수 있다.

**위험:** core의 한도는 체인별 저전력 정책을 표현하지 않고, 출처 `CONFIGURED_REGISTRY`는 인증이 아니다. 플러그인/전송 구현이 검증을 빠뜨리면 core가 의미 검증을 대신하지 않는다. 따라서 이 계약만으로 “범용 독립 검증기” 완료라고 판정할 수 없다.

### 2. 실행 경로와 플러그인 연결 — 부분 완료 / 구형 경로 정리는 미완료

- 새 경로는 `android/.../MobileNodeController.kt:38-54`의 registry가 플러그인을 골라 `MobileVerifier`를 만든 뒤 실행하고, `68-80`은 기본 registry에 Ethereum 플러그인과 HTTPS 전송을 넣는다.
- 현재 기본 목록에는 `EthereumMobilePlugin` 하나만 있다(`MobileNodeController.kt:71-76`). Bitcoin/Solana의 공통 런타임 플러그인은 확인되지 않았다. 이전 비트코인/이더리움 실행은 `NodeWorker.kt:47-70`의 별도 분기에서 기존 bridge/store로 실행된다. 같은 worker의 새 프로필 실행은 `NodeWorker.kt:38-45`, `133-219`에 따로 존재한다.
- UI는 새 프로필 시작과 더불어 고급 설정에서 구형 Bitcoin/Ethereum/Solana 호환 설정과 “이전 시험용 정기 확인 예약”을 노출한다(`StatusActivity.kt:108-175`, `225-239`). 따라서 단일 공통 엔진으로 정리된 상태가 아니다.
- Android의 가져오기 parser는 모든 출처 assurance를 `USER_DECLARED`로 강등한다(`NodeProfileStore.kt:65-73`). 반면 Ethereum plugin은 성공 출처 2개, 설정된 운영자 그룹 2개, 네트워크 그룹 2개를 요구한다(`adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumMobilePlugin.kt:12-24`; core 집계는 `MobileRuntime.kt:522-537`). 패키지 안에 사용자가 제공한 설정을 검증된 registry 신원으로 승격하는 관리 경로는 확인되지 않았다. 결과적으로 기본 프로필 import만으로 Ethereum 새 경로를 통과할 수 없다.
- 시작 화면의 enable 여부는 프로필 확인·플러그인·전송 존재만 본다(`StatusActivity.kt:338-345`). 실제 `start()`는 출처 정책 그룹까지 검사한다(`MobileNodeController.kt:92-106`). 설정에 따라 버튼 활성 상태와 실제 시작 가능성이 다를 수 있다.
- 새 실행 예약은 연결됨·배터리 부족 아님 제약의 WorkManager 15분 주기 작업이다(`StatusActivity.kt:387-397`). OS 지연/배터리 제한이 가능하므로 15분마다 반드시 실행된다고 보장할 수 없다. 또한 충전 중에만 실행되도록 새 경로가 제한되지는 않지만, 실행 시 배터리 부족/온도 조건으로 중단될 수 있다(`MobileRuntime.kt:158-177`).

**위험:** 이전 경로와 새 경로가 서로 다른 체크포인트 저장소·서명 기록·상태 표기를 사용한다. 어느 경로가 정식인지 혼동되며, 구형 경로가 사용자에게 “검증 완료”를 표시할 수 있다. 새 경로는 실사용 가능한 chain profile을 제공하는 신뢰 가능한 출처 registry가 없다.

### 3. 체크포인트와 실행 기록 — 부분 완료

- 새 경로는 profile import를 명시적 사용자 확인 없이는 저장하지 않고, update token의 이전 체크포인트 일치와 comparator의 `AFTER`를 요구한다(`NodeProfileStore.kt:35-45`, `75-85`). import 원본은 신뢰하지 않도록 source assurance와 trust flag를 낮춘다(`65-73`).
- `NodeWorker.kt:145-156`은 저장된 서명 기록이 profile current와 다를 때 이전/후보 관계를 확인해 crash recovery 후보를 구성한다. `175-211`은 VERIFIED record를 서명·저장한 후 checkpoint를 advance한다.
- `RecordStore.kt:15-16`은 AtomicFile 기반 기록 저장을 말하면서도 기록 파일과 체크포인트 파일 사이의 커밋은 원자적이지 않다고 명시한다. 코드가 서명된 후보를 남겨 복구하도록 설계했지만, crash/reboot 전체 행렬의 Android 시험은 확인되지 않았다.
- core 기록은 전송량/요청 수/시도 수를 기록하지만(`MobileRuntime.kt:338-375`), non-VERIFIED 시도 내역을 같은 서명된 일지에 축적하는 것은 이 경로에서 확인되지 않았다. 개별 측정 journal은 별도 영역이다.

**위험:** 복구를 “원자적 체크포인트 업데이트”라고 표현하면 과장이다. 저장과 advance 사이 중단·재실행, 서명 레코드 중복, profile 선택 변경을 Android 저장소에서 fault injection으로 확인해야 한다.

### 4. 중복 요청·연산·저전력 — 미완료

- `MobileVerifier.perform`은 실행 내 각 요청을 순서대로 호출하고 ledger에 세지만(`MobileRuntime.kt:452-489`), 이전 실행 결과를 재사용하거나 같은 증거 요청을 합치는 cache/coalescer는 없다.
- `EthereumMobilePlugin.kt:28-30`, `34-91`은 응답 의존형 단계 요청으로 Ethereum sync를 돌린다. 이는 워크플로를 가능하게 하지만 각 실행에서 시작점/현재 지점에 맞춰 다시 요청한다. 성공적으로 검증된 증거를 안전하게 재사용하는 로직은 core/Android 경로에서 확인되지 않았다.
- 실행 예산은 상한이지 하루 총 에너지/통신 예산이 아니다. 일별 전력 제한·검증 횟수와 지연의 정책, 앱 유휴 상태에서의 네트워크 깨우기 합치기, OS 배치 실행 결과를 측정해 선택하는 동작은 이 영역에서 확인되지 않았다.

**위험:** 중복 검증을 줄이려는 cache는 신뢰 앵커/포크 도메인/최신성/rollback 정책을 포함해야 한다. 검증 절차를 생략하는 단순 캐시로 대체하면 안 된다.

## 시험 상태 및 다음 구현

패키지의 `evidence/mobile1-jvm-validation-manual.log:1-11`은 직접 Kotlin compiler/JUnit으로 101개 시험 통과 및 Android 전송 클래스 분리 컴파일을 기록한다. 같은 로그가 Gradle 시험, Android 앱 컴파일/시험, APK, 공개 Beacon API, 실기기와 배터리 측정은 제외한다고 명시한다. 따라서 전체 실행 경로의 합격은 **미검증**이다.

다음 순서로 구현/검증해야 한다.

1. **출처 registry 실사용 경로:** 출시 설정 또는 서명 검증된 registry를 정의하고, 사용자가 입력한 운영자 표시가 자동으로 `CONFIGURED_REGISTRY`가 되지 않도록 한다. 서로 다른 사업자·네트워크 독립성의 검증 근거를 명시한다. Import → 확인 → start 시 실제 registry policy 충족/불충족 메시지를 시험한다.
2. **단일 실행 진입점:** Bitcoin/Ethereum/Solana 등 기존 부품을 registry 계약으로 연결하거나 지원 불가로 선명하게 표시한다. 구형 실행은 정식 시작 버튼·기록/체크포인트 경로와 분리 또는 제거하기 전에 데이터 migration 및 backward compatibility를 시험한다. UI enable 조건과 controller 조건은 동일 함수/결과를 사용하게 한다.
3. **저전력 안전 예산:** 별도 per-run 및 daily request/bytes/time/attempt budget을 설정하고, OS가 실제로 실행한 검증 횟수와 지연을 journal에 연결한다. 정상·취소·429/503·비정상 큰 응답에서 매 바이트/시도/요청이 ledger에 포함되는 모의 transport 테스트를 한다.
4. **체크포인트 crash consistency:** 기록 저장 후 checkpoint 갱신 전/도중/후 강제 종료를 주입하고, 재부팅 후 rollback 없이 복구되는지 테스트한다. 동일 후보 재수신, 변경 후보, 손상 파일, 선택 profile 변경, 키 회전 경우를 포함한다.
5. **중복 재사용:** cache를 도입하기 전에 증거 종류별 재사용 가능 기간과 묶임(체인·네트워크·anchor·fork version·committee/period·최신성)을 정의한다. hit/miss·만료·변조 테스트 및 cache를 비활성화한 검증 결과와 동등한 proof validation을 확인한다.
6. **검증 실행:** 코어 JVM/모든 어댑터 시험과 Android `testDebugUnitTest`/`assembleDebug`를 Gradle로 실행한다. 그 뒤 Android 기기에서 화면 꺼짐, 비충전, 통신 단절, 재부팅, OS 지연을 확인한다. 24h·72h·7d 배터리 수치는 별도 실기기 대조 기록 전까지 미검증으로 둔다.

