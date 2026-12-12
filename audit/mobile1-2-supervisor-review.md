# 모바일1-2 감독관 검토

검토 방식: 모바일1-1의 추출 기준판과 이번 작업 트리를 경로별로 대조하고, 작업자별 변경·실행 기록 및 원시 증거를 읽었다. Android Gradle 시험은 환경 문제로 실행 불가였다. 이번 감사에서 독립적으로 새 시험을 실행하지 않았으므로 아래 JVM 통과 수치는 작업자 실행 기록 및 포함된 로그를 인용한 것이며, 감독관의 재실행 결과로 표시하지 않는다.

## 코드 변경 범위

- Bitcoin production: `BitcoinHeader.kt`, `BitcoinLiveAdapter.kt`. Test: `BitcoinPowTest.kt`, `BitcoinLiveAdapterTest.kt`.
- Ethereum: 운영 Kotlin은 수정하지 않았다. Test `EthereumSyncCommitteeTest.kt`와 `src/test/resources/live-attempt/`에 공개 updates 응답/응답 헤더/실패 응답 기록을 추가했다.
- Android production: `BitcoinConfig.kt`, `HttpUrlConnectionEvidenceTransport.kt`, `MeasurementJournal.kt`, `MobileNodeController.kt`, `NodeWorker.kt`, `PeriodicNodeWork.kt`, `RunPolicy.kt`. Android test: `AndroidModuleTest.kt`, `HttpUrlConnectionEvidenceTransportTest.kt`, `NodeStartFlowTest.kt`.
- Fixture 정리: `android/app/build.gradle.kts`, `experiments/mobile1-independent-lab/app/build.gradle.kts`; 28개 복제 fixture assets 삭제, 루트 벡터 집합은 보존.
- `core/`, `settings.gradle.kts`, Bitcoin/Ethereum 외 운영 어댑터는 수정되지 않았다. 기준판은 별도 ZIP으로 보존되어 있다.

## 결과 기록과 한계

| 항목 | 기록된 결과 | 감독관 판정 |
|---|---|---|
| 전체 JVM suite | Kotlin 2.0.21 직접 컴파일/JUnit 101건 성공 (`evidence/mobile1-jvm-validation-manual.log`) | Gradle·Android 앱 시험과 별개 |
| Ethereum live test | K2 직접 컴파일, 22건 성공으로 작업자 보고 | updates 1회 수신과 period 전환만; bootstrap/finality timeout, 전체 live sync 아님 |
| BTC/HTTP 변경 시험 | 직접 JVM compile/수동 실행, W3 보고 23 BTC 테스트 및 11 transport 테스트 성공 | Gradle task가 아님; Android app Controller/JUnit 테스트 미검증 |
| Android Gradle | Gradle 8.13 및 8.10.2 다운로드에서 `Network is unreachable` | 앱 컴파일, app tests, APK 모두 미실시 |
| 외부 빌드 시도 | ephemeral build sandbox가 command 전에 `sandbox_stopped`/HTTP 410 | 외부 빌드도 미실시 |
| Android SDK/device | SDK/API jar 및 adb 확인 불가, 실제 폰 미사용 | minSdk26 D8, 설치, Doze/화면 꺼짐, 배터리 미검증 |
| 28개 fixtures | root `test-vectors/` 유지, 중복 app asset 제거; Gradle Copy task 추가 | task graph와 Android assets 병합은 미검증 |

## 구현 검토 메모

- Bitcoin 해시 재사용은 한 검증 실행 안에서만 이뤄져 mutable raw header에 대한 전역 캐시 신뢰는 만들지 않았다. 이는 해시 수 절감 자체를 전체 앱 비용/전력 절감으로 입증하지 않는다.
- 전송 보완은 Android Beacon transport와 Bitcoin adapter의 별도 HTTP 경로를 합치지 않았다. 단일 transport engine은 아직 없다. 두 출처가 다른 호스트인 사실만으로 운영자 독립성이 확인되지 않으므로 trusted source registry 검증이 필요하다.
- 충전 조건은 제거됐지만 WorkManager는 작업 실행 시각·화면 꺼짐·Doze 중 연속 실행을 보장하지 않는다. 온도/네트워크/배터리 제한은 남았다.
- measurement journal은 기기 관측치를 기록하지만 앱에 귀속되는 Wh/배터리 소모량을 측정하지 않는다. 1%/일 합격 수치는 아직 없다.
- 새 Beacon API 시험 데이터는 출처 하나의 114,795-byte updates body다. 실제 다른 operator의 같은 finalized root 대조는 수행되지 않았다.

## 출시 판단

이 판은 개발·검증 준비물이다. APK, 실제 기기 검증, 완전한 다중 체인 통합, 실시간 Ethereum finality, 앱 귀속 배터리 1% 미만을 입증하지 않았으므로 출시/완성 승인 조건을 충족하지 않는다.

