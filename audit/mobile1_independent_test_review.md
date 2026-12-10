# 모바일1 실행 구조·새 기술 채택 독립 검토

검토일: 2026-12-10 KST  
불변 기준: `mobile1-baseline/모바일1(2).zip`, SHA-256 `d204c6173c6fcdc4cd5861cc9475a4e8a83e0fc0780da3d25b0a9d140f829989`  
직전 개발판: `모바일1-통합개발.zip`, SHA-256 `57719dd0fdb4ac97346b6ad1242c0fca4a689e60f09bb97742301e0d945a67f`  
방법: 기준판과 개발판 코드를 읽기 전용으로 비교. 이 검토에서는 소스와 시험을 변경하거나 실행하지 않음.

## 판정

직전 개발판은 기준판을 보존한 별도 복사본이지만, “하나의 실행 구조”로 정리된 최종 프로그램은 아니다. 변경 대부분이 기존 Android 경로의 전송·화면·측정 표현을 직접 수정한 패치다. 따라서 직전 ZIP은 최종 원본이나 새 기술 채택 승인판으로 취급하면 안 된다. 다음 판은 기준 ZIP에서 새 작업본을 다시 만들고, 후보 구현은 `experiments/` 같은 독립 폴더에서 먼저 비교해야 한다.

직전 판에서 같은 기능을 새로 복제한 흔적은 제한적이다. 측정 journal의 저장 포맷을 유지한 채 의미 표시를 고쳤고, 시작 정책 검사는 controller의 단일 `preflight()`를 화면과 실제 시작이 공유한다. 그러나 앱 전체에는 legacy/runtime의 두 실행 경로와 두 예약 경로가 그대로 남아 있어 중복 실행·기록·체크포인트 소유권 문제는 해결되지 않았다.

## 확인된 실행 경로 중복

| 경로 | 예약 및 진입 | 작업 조건·상태 | 기록/체크포인트 |
|---|---|---|---|
| Legacy | `PeriodicNodeWork.schedule()` 및 `NowNodeWork.schedule()` → `NodeWorker` (profile ID 없음) | 충전·비종량 네트워크·배터리 부족 아님. `NodeWorker`가 Bitcoin/Ethereum bridge를 호출하고 최대 5분 루프에서 10초 간격으로 상태를 polling | 구형 `RecordStore`, `CheckpointStore`, `EthereumCheckpointStore`, 기존 preferences 경로 |
| MobileRuntime | `StatusActivity.enqueueMobileWork(profileId)` → profile별 고유 periodic work → 같은 `NodeWorker` (profile ID 있음) | 연결된 네트워크·배터리 부족 아님. `MobileVerifier`, bounded run control, profile별 실행 | `VerifiedRunRecord`/새 `RecordStore`/`NodeProfileStore.advance()` |

코드 근거:

- `android/app/src/main/java/org/publicphoneverifier/android/PeriodicNodeWork.kt:13-31`: legacy 15분 periodic + one-shot 예약, 충전 및 unmetered 조건.
- `StatusActivity.kt:406-418`: 각 profile에 별도 이름의 15분 periodic work를 예약한다. 여러 profile을 선택/유지하면 작업 요청이 여러 개 생길 수 있다.
- `NodeWorker.kt:38-46`: profile ID가 있으면 MobileRuntime으로 분기하고, 없으면 legacy chain preference 경로를 계속 실행한다.
- `NodeWorker.kt:47-115`: legacy Bitcoin/Ethereum bridge 호출, 별도 기록 서명과 checkpoint 저장.
- `NodeWorker.kt:133-219`: runtime profile 경로, profile별 signed record와 checkpoint advance.
- `NodeWorker.kt:75-97`: legacy 작업은 작업 중 10초마다 charging/temperature/network/worker-stop 상태를 polling한다.
- `StatusActivity.kt:160-175`: 고급/이전 시험 메뉴에서 legacy 예약도 노출한다. 종료 버튼은 선택된 profile의 runtime work를 취소하며 legacy 예약을 취소하지 않는다.

위 상태만으로 사용자가 현재 두 경로를 동시에 실행 중이라고 단정할 수는 없다. 다만 코드상 두 예약 경로가 등록 가능하고 같은 worker에서 서로 다른 저장·상태 경로를 쓴다. legacy 경로를 지우기 전에는 예약 이름, 고급 메뉴, preference import, 실제 사용자 데이터, test fixture, Android settings/module dependency를 모두 추적해야 한다.

## 직전 변경의 범위와 미해결점

직전 ZIP의 변경 파일은 Android HTTP transport, `MeasurementJournal`, `MobileNodeController`, `StatusActivity`, Android unit tests, 배터리 절차, 통합 보고/evidence다. 전송 retry 회계와 정책 start gate, 정직한 배터리 표현을 개선했지만, 기존 구조를 새 독립 기술과 동일 조건으로 비교한 결과는 아니다. Android unit tests, Android app build, APK, 실기기 실행도 미실시다.

이번 개선으로 해결되지 않은 핵심 구조:

1. legacy와 runtime 경로가 같은 `NodeWorker`/앱에서 공존한다.
2. Android registry에는 Ethereum runtime plugin만 있고, imported profile의 user-declared sources가 configured registry policy를 통과하지 못해 기본 앱 흐름에서 실행 불가다.
3. Bitcoin runtime plugin은 없다. Legacy Bitcoin proof는 고정 anchor를 요구하고, generic plugin의 caller-supplied `current`는 이전 검증에서 왔음을 스스로 증명하지 않는다. 단순 wrapper는 허용하면 안 된다.
4. Solana Alpenglow adapter는 앱의 새 runtime registry/build path에 포함되지 않았다.
5. `RecordStore`와 profile checkpoint 저장의 crash consistency는 Android 전체 fault-injection matrix로 입증되지 않았다.
6. 1%/day, 0.5%/day, Doze·screen-off·unplugged 운용은 실기기에서 측정되지 않았다.

## 새 기술의 독립 실험 후보와 동일 조건 비교

가장 구체적인 저위험 실험 후보는 **profile별 periodic 작업을 단일 due-profile coordinator로 합치는 예약 기술**이다. 현재 runtime은 profile ID를 work input에 넣어 profile별 periodic job을 만든다. 후보는 별도 coordinator 하나가 같은 시간 구간에서 due profile 목록을 가져와 순차 실행하는 방식이다. 후보가 같은 수의 성공 검증·같은 freshness 기한을 유지하면서 worker 시작 수, network wake request, CPU time을 줄이는지 비교할 수 있다.

이 후보는 독립된 프로토타입으로만 시작하고 기존 WorkManager 경로를 수정하지 않는다. chain verifier를 복사하지 말고 기존 plugin/`MobileVerifier`를 호출하는 경계만 흉내 내야 한다. WorkManager/OS가 실제 alarm을 coalesce할 수 있으므로 논리 worker 수 감소만으로 배터리 절감을 선언하지 않는다.

### 동일 조건 고정표

| 비교 입력/제약 | 양쪽에 고정할 값 |
|---|---|
| profile | 1개, 2개, 4개; 동일 chain/profile ID 및 동일 trust anchor/current |
| 실행 주기 | 15분 요구 cadence; phase offsets 0/1/7분을 동일하게 적용 |
| 증거 workload | 같은 fixture, 같은 성공 검증 횟수, 같은 source policy와 failure cases |
| 네트워크 | 요청 수, 물리 시도 수, 수신/송신 bytes, 429/503, timeout 및 source failure 동일 |
| 시간/정확성 | 성공 결과·checkpoint가 같아야 함; freshness/최대 지연 사전 제한 동일; candidate는 지연을 숨기지 않음 |
| Android/OS | 실험 후 동일 Android 버전·기기·제약에서 WorkManager integration test; OS 실행시각은 관측값으로 기록 |

### 먼저 통과해야 하는 자동 시험

- profile 1/2/4개의 정상 주기에서 양 경로의 검증 완료 수, 결과, 마지막 확정 checkpoint가 정확히 같다.
- candidate는 due가 아닌 profile을 돌리지 않고, overdue/미실행을 완료 수로 세지 않는다.
- coordinator 재시작·동시 enqueue·실행 중 취소에서 같은 profile을 중복 수행/저장하지 않는다.
- 한 profile 실패가 다른 profile의 result/checkpoint를 바꾸지 않는다.
- OS defer, network unavailable, battery-not-low false, 429/503/timeout 뒤에 due state가 유실되지 않는다.
- 동일 proof fixture를 통한 검증 바이트·요청·source provenance·서명 기록이 두 경로에서 같고, candidate가 검증 단계를 건너뛰지 않는다.
- 결과 비교에서 성공 수 또는 freshness가 하나라도 나빠지면 candidate는 실패다. worker count가 줄었다는 이유만으로 채택하지 않는다.

### 효율 비교 기준

같은 workload에서 worker invocation 수, 실제 네트워크 연결 수, 요청/재시도/byte 수, plugin CPU time, worker wall time을 기록한다. 후보의 우수성은 정확성·성공 횟수·freshness가 동등한 상태에서 여러 profile 시 worker invocation이나 측정 가능한 wakeups가 반복해서 감소해야 인정한다. OS가 이미 예약을 합쳤다면 실제 device wakeup 차이는 없을 수 있으므로 후보가 우수하지 않다고 판정해야 한다.

## 배터리·실기기 결과로 증명할 수 없는 것

- JVM scheduler simulation은 Android JobScheduler/WorkManager가 실제로 몇 번 깨웠는지 증명하지 않는다.
- 실제 phone에서 화면 꺼짐, Doze, 제조사 절전, 미충전 실행은 ADB/system traces 및 기록이 있는 실기기 시험으로 따로 확인해야 한다.
- battery integer percentage, CPU simulation, 요청 수는 app-attributable mAh 또는 1% 이하를 증명하지 않는다.
- 시험 workload가 0회/기준 미달이면 낮은 배터리 수치는 합격이 아니다.
- saved mainnet fixture와 public API timeout/404 기록은 현재 live chain sync 성공의 근거가 아니다.
- Android/JVM unit tests는 APK 설치·API 26 호환·background execution을 증명하지 않는다.
- 사용자 지정 profile의 URL/운영자 문자열은 registry identity나 서로 다른 operator/network를 증명하지 않는다.

## 교체 및 legacy 제거의 안전 관문

1. 불변 baseline hash를 새 작업의 read-only 원본으로 유지하고 실험·candidate를 별도 폴더에 둔다.
2. current와 legacy 기능을 호출 그래프, 예약 이름, UI entrypoint, 저장 파일, Gradle module dependency 단위로 목록화한다.
3. 후보가 같은 fixture와 입력에서 기존 결과를 완전히 재현하고, 위 same-condition test 및 자원 개선 조건을 통과할 때만 production 경로로 채택한다.
4. 후보를 production 한 경로에 연결한 뒤 전체 core/adapter/Android 통합 시험을 수행한다. legacy를 잠시 유지해야 하는 migration code는 별도 분기/기능으로 표시하고 정식 실행되지 않는 것을 시험한다.
5. 저장소 migration, 중복 예약 제거, 취소/재부팅/crash recovery, 지원 체인 상태가 검증된 뒤 legacy scheduler/worker/UI/store를 제거한다. 이름 변경이나 설정 파일에서 빼는 것만으로 제거 완료로 세지 않는다.
6. 변경된 dependency graph에서 compile/test/APK를 재현하고 clean install/upgrade 시나리오를 시험한다. 못한 Android/device/battery 항목은 미실시로 남기고 release 승인을 하지 않는다.

## 감독관 최종 판단

모바일1은 지금 “개발판을 한 번 더 패치해 최종 ZIP으로 정리”하는 단계가 아니다. 먼저 새 실행 구조 candidate를 독립적으로 작성하고 기존 runtime과 동등성/비용을 검증해야 한다. 직전 수정 ZIP은 그 검토에 쓸 수 있는 이력 자료지만, user의 no-add-on 규칙에 맞는 최종 구조는 아니다. 신뢰·verification correctness를 해결하지 못하는 대체 기술은 production으로 옮기지 말아야 하며, battery gate는 별도 실기기 검증 전까지 미통과다.
