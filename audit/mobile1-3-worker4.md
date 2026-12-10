# 모바일1-3 새워커4 작업 기록

## 범위와 변경 파일

- 이번 모바일1-3 작업에서 실제로 바꾼 `android/app/src/main/java/org/publicphoneverifier/android/NodeWorker.kt`: legacy worker 완료 직전 battery-temperature 재확인, coroutine cancellation 시 active executor/task 정리, mobile profile run 전체의 monotonic 5분 경과와 최종 battery/temperature 검사.
- `android/app/src/test/java/org/publicphoneverifier/android/RunPolicyTest.kt`
- `android/app/src/test/java/org/publicphoneverifier/android/MeasurementJournalTest.kt`
- `audit/mobile1-3-worker4.md`

아래 기능과 파일은 모바일1-2에서 이미 구현되어 모바일1-3 기준판에 그대로 상속된 내용이며 이번 작업의 신규 성과로 계산하지 않는다.

- `PeriodicNodeWork.kt`: 충전 없이 `UNMETERED` 및 `batteryNotLow`로 정기/일회성 WorkManager 작업을 예약.
- `BitcoinConfig.kt`: `WifiReadiness.ready`에서 충전 조건을 제외하고 수동 예약을 허용.
- `MeasurementJournal.kt`: charge counter/current/voltage 및 monotonic elapsed 기록, 시작 시 RUNNING row의 AtomicFile 저장, 재시작 때 미완료 상태 표시.
- `RunPolicy.kt`: 충전 비의존 Wi-Fi/비종량/배터리/온도 시작 및 중단 정책.

별도 스케줄러, 앱 빌드 설정, `StatusActivity`, core, 전송 및 검증 컨트롤러는 변경하지 않았다.

## 실행 경로 조사와 변경

앱의 work scheduling과 charge-independent policy는 모바일1-2에서 상속된 내용이다. 모바일1-3 worker4는 기존 unique WorkManager 작업을 유지했고 새 scheduler나 reboot receiver를 추가하지 않았다. 실제 모바일1-3 diff는 NodeWorker의 안전 종료 보강과 W4 전용 시험 파일이다.

이번 작업에서 legacy worker가 검증 완료 직전에 battery temperature를 한 번 더 확인하고, profile runtime도 결과를 commit하기 직전 5분·battery-not-low·temperature를 다시 검사한다. profile budget 자체는 기존처럼 5분 이내로 제한된다. 코루틴 취소 또는 worker 종료 시 실행 중 task와 executor를 취소해 자원 정리를 보강했다. 충전 비의존 정책, RUNNING marker, start/end sensors, AtomicFile recovery는 모바일1-2에서 상속된 동작이며 신규로 주장하지 않는다.

측정 저널은 작업 시작 직후 `RUNNING` 행을 AtomicFile에 기록한다. 다음 실행에서 완료되지 않은 이전 행을 `PROCESS_RESTART_BEFORE_RESULT`로 남기고, 정상 종료 시 run ID로 행을 갱신한다. 기록 항목은 시작/끝 벽시계와 monotonic 경과시간, 배터리 정수 잔량, 배터리 온도, 지원 기기에서 읽은 charge counter/current/voltage, 수신 바이트, 결과, 중단 이유다. 기존 v1 행은 새 필드가 없어도 읽는다. Android charge counter/current는 기기에서 미지원일 수 있다. counter의 단기 차이는 앱 귀속 소비량이 아니므로 앱 추가 배터리 사용량은 계속 `미측정`이다.

## WorkManager와 기기 제한

- `PeriodicWorkRequest` 최소 반복 간격은 코드에서 15분이다. 요청 간격은 실행 시각 보장이 아니다.
- WorkManager는 조건이 맞을 때 작업을 예약하고 OS가 Doze, 백그라운드 제한, 네트워크, 배터리, OEM 정책에 따라 실행을 늦추거나 중단할 수 있다. 화면 꺼짐 상태에서 매 주기 실행을 보장하지 않는다.
- Android WorkManager에는 Wi-Fi 전용 제약이 없다. `UNMETERED`는 요금제 비종량 네트워크 제약이며 Wi-Fi 자체를 의미하지 않는다. worker가 실제 Wi-Fi 상태를 다시 확인한다.
- 작업 당시 중간 스냅샷에는 선택 프로필이 `NetworkType.CONNECTED`를 사용하고 구형 시험 예약 UI가 남아 있었다. **최종 모바일1-3 스냅샷에서는 worker5가 선택 프로필을 `UNMETERED`로 바꾸고 구형 예약 버튼/helper를 제거했다.** 이 UI/build 정리는 worker5의 변경이며 worker4 산출물로 계산하지 않는다.
- WorkManager 자체의 저장/재예약에 맡겼으며 별도 재부팅 receiver나 대체 scheduler를 추가하지 않았다. 사용자가 앱을 강제 종료했거나 OEM이 백그라운드 작업을 제한한 경우 실행 시각과 재개 시점을 보장할 수 없다.
- 시작 중 기록은 다음 작업이 시작될 때 이전 미완료 행을 복구 표시한다. 기기가 다시 켜지지 않거나 WorkManager가 후속 작업을 실행하지 않으면 `RUNNING` 행은 남을 수 있다.

## 같은 기기 전력 시험에 대해

저널은 작업 단위 관측값만 남기며 24시간 baseline/control 세션을 자동으로 만들거나 배터리 사용량을 앱에 귀속하지 않는다. 24/72시간 시험은 같은 기기에서 설정과 사용 패턴을 맞춘 앱 활성 기간과 앱 비활성 control 기간을 따로 측정하고, 시작/끝 충전량, 온도, 검증 수·성공률, 지연/누락, 네트워크량을 함께 비교해야 한다. 짧은 작업의 charge counter delta나 배터리 정수 퍼센트는 1% 합격 판정 근거가 될 수 없다.

## 시험 결과

요청한 명령:

```sh
cd android
./gradlew testDebugUnitTest
```

실행 결과: **미실시**. Gradle wrapper가 `https://services.gradle.org/distributions/gradle-8.13-bin.zip`을 받으려다 `java.net.SocketException: Network is unreachable`로 종료됐다. 로컬 Gradle 8.13 배포본과 Android SDK/android.jar/adb도 없다. 따라서 Kotlin/Android 컴파일, Robolectric 시험, APK 조립, WorkManager 기기 실행은 검증되지 않았다. 추가한 `RunPolicyTest`와 `MeasurementJournalTest`도 실행되지 않았다.

실제 Android 휴대폰이 없어 24시간/72시간/7일 battery, thermal, Doze, 재부팅 시험은 **미실시**다. 배터리 절감률이나 실기기 자동 실행 성공을 주장하지 않는다.
