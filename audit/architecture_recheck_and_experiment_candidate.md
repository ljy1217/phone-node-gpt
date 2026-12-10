# 모바일1 실행 구조 재점검 및 비교 실험 후보

## 비교 기준

- 최신 기준 ZIP: `mobile1-baseline/모바일1(2).zip`
- 기준 SHA-256: `d204c6173c6fcdc4cd5861cc9475a4e8a83e0fc0780da3d25b0a9d140f829989`
- 대조 복사본: `mobile1-baseline/extracted/모바일1`
- 이전 통합 개발판: `mobile1-work-next/모바일1`
- 비교는 읽기 전용이다. 기준 ZIP과 두 코드 사본의 소스는 수정하지 않았다.

## 감독관 판단

이전 통합판은 최종 구조로 채택할 수 없다. 기준판 대비 변경은 Android transport retry, Journal/UI 문구, start preflight 등 8개 파일에 국한됐다. 공통 실행 경로 정리, 체인 플러그인 교체, legacy 제거, Android 앱 빌드 및 실기기 시험은 이뤄지지 않았다. 따라서 이를 "새 실행 구조"나 "저전력 개선 완료"라고 부를 근거가 없다.

현재 가장 큰 구조 중복은 `NodeWorker`의 두 진입 경로와 이 경로에 매달린 두 종류의 WorkManager 예약이다.

| 경로 | 진입/예약 | 제약과 동작 | 저장/판정 경계 |
|---|---|---|---|
| profile 기반 runtime | `StatusActivity.enqueueMobileWork(profileId)`가 profile마다 별도 unique periodic work를 15분 간격으로 등록 (`StatusActivity.kt:385-397`) | CONNECTED + battery-not-low. OS가 실제 실행시각을 보장하지 않는다. | `MobileNodeController`/`MobileVerifier`/`RecordStore`/`NodeProfileStore` 경로. `NodeWorker.kt:38-45, 133-218` |
| legacy chain 설정 | 고급 메뉴의 `PeriodicNodeWork.schedule()`와 미사용/별도 호출 가능한 `NowNodeWork.schedule()` (`StatusActivity.kt:171-175, 225-240`; `PeriodicNodeWork.kt:13-32`) | charging + UNMETERED + battery-not-low. 한 개 legacy chain setting을 기준으로 잡는다. | `BitcoinAdapterBridge` 또는 `EthereumAdapterBridge`, legacy checkpoint/record stores, preferences. `NodeWorker.kt:47-129` |

두 경로는 동일한 `NodeWorker`를 쓰지만 `INPUT_PROFILE_ID`의 유무로 서로 다른 구현, trust/profile 데이터, checkpoint 저장소와 상태 key를 사용한다. `NodeWorker.kt:38-45`는 profile이 오면 새 경로를 실행하고 반환하고, 값이 없으면 구형 체인 설정 분기로 간다. 이것은 단순 코드 중복만이 아니다. 같은 앱에 2개의 시작·예약·기록·checkpoint 정책이 공존해 제품상 어떤 경로가 정식인지 불분명하다. 기존 저장 데이터를 확인하지 않고 legacy path를 삭제하면 checkpoint/history 손실 위험이 있다.

Legacy 경로는 blocking adapter 호출을 `FutureTask`로 돌리고 최대 5분 동안 10초마다 시간·충전·온도·Wi-Fi·종량 여부·배터리를 다시 확인한다 (`NodeWorker.kt:54-97`, `RunPolicy.kt:3-11`). 이 10초 반복 확인은 한 작업당 CPU wake-up을 최대 약 30회 만들 수 있지만, 이 코드만으로 배터리 소비량을 계산할 수는 없다. 새 profile 경로는 global bounded control과 sensor guard를 쓰지만, profile마다 주기 work가 생길 수 있다.

Android WorkManager는 periodic request를 예약하는 정책을 OS에 맡긴다. `15 minutes`는 Android가 매 정확히 15분에 한 번 휴대폰을 깨운다는 증거가 아니다. 별도 periodic work 요청이 여러 개여도 JobScheduler가 같은 기상 구간으로 묶을 가능성이 있다. 따라서 `profile 수 × 96회`를 실제 기상 횟수로 산출하지 말고 실제 Worker invocation과 OS wake event를 기기에서 세야 한다.

## 가장 가치 있는 독립 실험 후보

**후보: 단일 모바일 Coordinator가 모든 due profile을 한 번에 가져와 예약하는 실행 구조.** 새 코드는 앱의 production 경로와 분리된 `experiments/mobile1-batch-coordinator/`에서 구현한다. 기준판 `NodeWorker`/WorkManager code를 고치거나 복사해 덧붙이지 않고, 입력 모델·스케줄러·mock chain runner를 독립 Kotlin/JVM 프로그램으로 작성한다.

### 입력과 출력

- 입력: profile ID, chain/network ID, validated trust/current checkpoint, 각 profile의 최대 허용 freshness age, 기존 per-run request/byte/time budget, 모의 증거 fixture와 동일한 가상 시간표.
- 결과: 각 due profile에 대한 실행 시작·완료 시각, 검증결과, candidate checkpoint, transport bytes/requests, CPU duration, 다음 due 시각 및 누락/연기 이유.
- baseline: profile마다 현재처럼 독립적인 15분 periodic work를 요청하는 event model.
- 후보: 하나의 15분 Coordinator periodic work가 같은 due window의 모든 profile을 실행한다. 체인별 evidence 검증과 per-run budget은 그대로 독립된다. chain proof를 건너뛰거나 공유 verifier result를 재사용하지 않는다.

### 동일 조건 비교

같은 profile 수(1, 2, 4), 동일한 시작 offset, 같은 mock fixture, 신뢰 anchor, proof algorithm, 네트워크 지연/오류, per-run budget, 최소 검증 횟수와 최대 freshness age를 baseline과 candidate에 준다. 정상·응답지연·429/503·timeout·앱 프로세스 재시작 상황을 같은 seed로 반복한다.

초기 JVM 비교 지표:

1. profile별 검증 성공/실패 수, 검증 순서, candidate checkpoint 및 proof digest가 같은지.
2. 단일 chain proof의 계산량/실제 proof 호출 수가 baseline과 candidate 사이에 같은지.
3. 논리 WorkManager request 수 및 app Worker invocation 수.
4. 요청·시도·송수신 바이트, CPU time, 전체 실행 duration, 최대 freshness age와 지연·누락 수.
5. 한 profile의 느린 증거가 뒤의 profile을 최대 stale age 너머로 밀어내는지.

### 불변 조건/합격 기준

- 동일한 체인 input에 대해 두 구조의 cryptographic assessment, VERIFIED eligibility, evidence digest, checkpoint candidate가 같아야 한다.
- 후보는 proof 검증 횟수·threshold·proof path를 생략할 수 없다. Worker나 HTTP scheduling 성공만으로 VERIFIED를 만들 수 없다.
- request/attempt/byte/deadline 예산과 fail-closed 결과를 profile별로 유지한다. 미완료 profile의 candidate/record/checkpoint는 생성·저장하지 않는다.
- 동시에 실행되는 동일 profile work는 한 번만 실행되며, 죽음/재시작/재실행 시 rollback·중복 commit이 없어야 한다.
- 최소 workload 및 최대 신선도 조건은 baseline과 candidate에서 동일하게 사전 고정한다. candidate의 successful verification count가 낮아져 절감처럼 보이면 실패다.
- JVM에서 logical Worker invocation 감소는 실험 결과일 뿐 battery 절감 증거가 아니다. 후보 채택은 같은 기기, 같은 network, 같은 workload로 app-on/off 24h/72h/7d 시험에서 실제 wake lock/CPU/mAh/온도/bytes가 개선되고 신선도/누락률이 악화하지 않을 때만 검토한다.

### 중단/폐기 조건

동일 proof 결과를 유지하면서 실제 기기에서 wakeups·mAh가 줄지 않거나, freshness/stale age·누락·열·재시도·checkpoints가 불리하면 후보를 최종 프로그램에서 제외한다. 모의 시간표에서만 우수하거나 WorkManager 스케줄러가 이미 OS 차원에서 동등하게 묶는 경우도 채택하지 않는다.

## 교체 순서 제안

1. baseline ZIP과 변경판을 불변·검토 대상으로 보존한다.
2. 독립 experiment 폴더에 candidate implementation, deterministic fixtures, runner, tests를 작성하고 단일 명령으로 반복 실행 가능하게 한다.
3. 같은 입력/seed에서 baseline vs candidate 원시 결과 JSON/CSV를 만든다. proof count/digest/checkpoint/bytes/CPU/invocation/staleness를 비교한다.
4. candidate가 코드 수준에서 개선되고 proof behavior가 동등할 때만 별도 app integration branch에 wiring prototype을 만든다. integration test와 rollback/failure cases 없이 production legacy 경로를 삭제하지 않는다.
5. Android Gradle/APK와 실기기 A/B gate를 통과한 뒤 하나의 writer/runner로 절체하고, dependency scan을 통과한 legacy work, bridge, storage와 UI entry point만 제거한다.

## 현재 판정

현재 코드에 붙은 두 경로의 구조 중복은 확인됨. 통합판 변경만으로 구조가 통일됐다는 주장은 불가. Coordinator candidate는 아직 이 보고서의 실험 아이디어이며, 코드·시험 구현 또는 배터리 절감 결과가 아니다. 변경 소스 없음, 시험 실행 없음.
