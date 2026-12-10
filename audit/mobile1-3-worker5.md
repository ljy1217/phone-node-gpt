# 모바일1-3 새워커5 — Android 빌드·앱 통합 점검

작성: 2026-12-10
대상: `android/` 앱 및 Gradle 설정

## 빌드 환경 복구 시도

확인된 실행 환경:

- 시스템 `/usr/bin/java`: OpenJDK 21.0.13.1
- 별도 로컬 JDK 17: `/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17` (Temurin 17.0.21.1, `java` 및 `javac` 실행 확인)
- Android Gradle Plugin: 8.13.2
- Android wrapper: Gradle 8.13
- 앱 설정: `compileSdk 35`, `targetSdk 35`, `minSdk 26`, Java/Kotlin toolchain 17
- `gradle`, `sdkmanager`, `adb` 실행 파일 및 `ANDROID_HOME`/`ANDROID_SDK_ROOT` 설정 없음
- 파일 시스템 전체 검색에서 `android.jar` 없음. Gradle 8.13 캐시는 0바이트 `.zip.part`와 lock 파일뿐임.

명령을 실행했습니다. 작업 디렉터리는 `android/`입니다.

```sh
JAVA_HOME=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17 \
PATH=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17/bin:$PATH \
./gradlew :app:testDebugUnitTest :app:assembleDebug --stacktrace
```

JDK 17로 wrapper가 시작됐지만 Gradle 배포판을 받는 단계에서 종료됐습니다.

```text
Downloading https://services.gradle.org/distributions/gradle-8.13-bin.zip
java.net.SocketException: Network is unreachable
```

종료 코드 1입니다. AGP 공식 8.13 호환표상 필요한 최소 Gradle은 8.13, JDK는 17, 기본 Android Build Tools는 35.0.0입니다. 현재 JDK 요구 조건은 충족하지만 Gradle 배포판과 Android SDK Platform 35/Build Tools가 없어 시험 및 패키징은 실행할 수 없습니다. 참고: [AGP 8.13 release notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes).

`adb`와 APK 파일이 없어 기기 설치·서명 검증도 하지 않았습니다. APK를 생성했다고 보고하지 않습니다.

## 앱 및 벡터 연결 점검

- `StatusActivity`의 시작 동작은 확인된 프로필을 WorkManager에 넣고, `NodeWorker`는 해당 프로필을 받아 core `MobileVerifier` 및 `MobileRuntimeBindings`로 이어집니다.
- 현재 기본 runtime registry는 `EthereumMobilePlugin` 하나만 등록합니다. Alpenglow는 앱 UI에서 확인 불가로 표시됩니다. Bitcoin에는 별도 legacy bridge 경로가 있지만 profile 기반 `노드 시작` 동작에서 Bitcoin profile을 실행할 플러그인은 확인되지 않습니다. 체인별 실행 경로를 실제 앱에서 완성했다고 간주할 수 없습니다.
- Android 앱의 하드웨어 키 생성·증명 체인 내보내기와 키 증명서 파서는 구현되어 있습니다. 테스트는 ASN.1 challenge/security-level parsing 중심이며, 신뢰 루트·폐기 목록을 포함한 전체 인증서 체인 검증과 실기기 StrongBox/TEE 생성 시험은 이 환경에서 수행되지 않았습니다.
- 기준 벡터 28개는 저장소 루트 `test-vectors/`에 단일 원본으로 남아 있습니다. 제품 Android 앱과 독립 실험 앱의 커밋된 `assets/fixtures/` 사본은 없습니다. 두 앱의 Gradle 설정은 기준 벡터를 빌드 시 `build/generated/fixture-assets/fixtures`로 복사하고 해당 디렉터리를 assets source set에 추가합니다. 앱에서 사용하는 `fixtures/...` 경로를 유지합니다.
- Android app 단위 시험의 작업 디렉터리는 저장소 루트로 고정되어 루트 `test-vectors/`를 참조하도록 설정되어 있습니다.

## 미검증 위험 및 다음 빌드 조건

Gradle wrapper 다운로드가 막혀 Kotlin DSL과 실제 AGP task graph를 실행하지 못했습니다. 특히 생성 asset Copy 작업이 `preBuild` 후 asset merge보다 먼저 실행되는지는 task graph로 확인되지 않았습니다. 로컬 실행에는 Gradle 8.13 배포본, Android SDK Platform 35와 Build Tools 35.0.0이 추가로 필요합니다. 확보 후 아래 명령을 다시 실행해야 합니다.

```sh
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

그 결과 없이 Android 단위 시험, APK 생성·서명, 기기 설치를 통과로 판정하지 않습니다.

## 프로필 예약 및 이전 UI 경로 정리

감독관이 지적한 상태를 확인했습니다. `StatusActivity`에는 프로필 기반 `enqueueMobileWork()`와 고정 작업 이름을 쓰는 이전 `PeriodicNodeWork.schedule()` 버튼이 함께 있었습니다. 프로필 작업은 `CONNECTED`를 요구했지만 공용 `PeriodicNodeWork`와 정책은 `UNMETERED`를 요구했습니다. 이전 버튼 안내에는 이미 코드에서 제거된 충전 조건도 남아 있었습니다.

수정 사항:

- 화면의 이전 정기 예약 버튼과 오래된 충전 안내를 제거했습니다.
- 앱 화면이 열릴 때 이전 고정 이름 정기 작업의 취소를 요청해 이전 설치에서 남은 중복 예약을 정리합니다. 새 프로필 예약은 기존 profile-ID별 unique WorkManager 경로를 사용합니다.
- 프로필 예약도 `UNMETERED`와 배터리 부족 아님 조건을 요구하도록 공용 예약 정책과 맞췄습니다. `MobileRuntimeReadinessProbe`도 현재 네트워크의 `NET_CAPABILITY_NOT_METERED` 상태를 확인하여 종량제 네트워크를 실행 가능으로 표시하지 않습니다.
- 이전 체인별 설정/Bitcoin UI는 삭제하지 않았습니다. 설정이 프로필 기반 시작과 별도이며 저장만으로 작업을 예약하지 않는다는 안내를 추가했습니다. Bitcoin legacy UI 제거는 정책 확인이 필요하므로 유지했습니다.
- `StatusActivitySchedulingTest.kt`를 새 시험 파일로 추가했습니다. 기존 `AndroidModuleTest.kt`와 W4의 시험 파일은 수정하지 않았습니다.

검증 시도: 위 수정 뒤에도 `./gradlew :app:testDebugUnitTest :app:assembleDebug --stacktrace`를 JDK 17로 재실행했습니다. Gradle 8.13 배포 다운로드에서 동일하게 `java.net.SocketException: Network is unreachable`로 종료 코드 1입니다. 새 UI 시험과 task graph는 미실행입니다. 기존 scheduler를 Activity 생성 시 취소 요청하는 동작의 WorkManager 런타임 효과도 기기에서 미검증입니다.

외부 빌드 실행기: 총괄 보고에 따르면 앞선 Vercel sandbox v2/v3/v4 생성 시도는 400 `bad_request`였습니다. 타임아웃 수정 뒤 새 v4 sandbox 생성은 성공했지만 첫 명령은 실행 전에 HTTP 410 `sandbox_stopped`로 끝났습니다. 코드가 업로드되거나 빌드된 적은 없습니다.

## 추가 정리 및 최종 시험 재시도

추가 소스 점검에서 `requestImmediateCheck()`와 `showPending()`은 호출 지점이 없는 과거 실행 경로였습니다. 프로필 예약 흐름과 혼선을 줄이기 위해 `StatusActivity`에서 이 두 private helper를 제거했습니다. `NowNodeWork`/`PeriodicNodeWork`의 W4 소스 및 시험 파일은 수정하지 않았습니다. W4의 `RunPolicyTest.kt`도 건드리지 않았습니다.

`android/app/src/main/java/org/publicphoneverifier/android/MobileNodeController.kt`의 미과금 네트워크 확인은 기존 `RunReadiness`와 동일하게 `NetworkCapabilities.NET_CAPABILITY_NOT_METERED` 상수를 사용합니다. UI source scan에서 이전 정기 예약 버튼, 이전 즉시 실행 helper, 충전 필요 안내는 더 이상 남지 않았습니다. 설정 화면은 이전 설정임을 명시하고 보존했습니다.

마지막 전체 재시도(위 UI/helper 변경 포함):

```sh
cd android
JAVA_HOME=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17 \
PATH=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17/bin:$PATH \
./gradlew :app:testDebugUnitTest :app:assembleDebug --stacktrace
```

결과: Gradle 8.13 다운로드 중 `Network is unreachable`, 종료 코드 1. 변경된 코드와 새 `StatusActivitySchedulingTest.kt`는 컴파일/실행되지 않았습니다.

## 이전 1회 작업 예약 마이그레이션

추가 리뷰에서 `NowNodeWork`의 static unique name `bitcoin-one-time-check-v2`도 남은 이전 작업임을 확인했습니다. 앱 화면 생성 시 `LegacyNodeWorkMigration`이 `public-node-check-v1`, `bitcoin-one-time-check-v2`, 그리고 한 단계 더 오래된 `bitcoin-one-time-check-v1` 이름의 취소를 WorkManager에 요청합니다. 이 세 이름은 현재 `PeriodicNodeWork`/`NowNodeWork` 정의를 읽어 확인했습니다. profile-ID별 `mobile-runtime-*` 작업 이름은 대상에 넣지 않습니다. 저장된 서명 기록·신뢰 프로필·체크포인트에는 접근하거나 삭제하지 않습니다.

이를 위한 독립 `LegacyNodeWorkMigrationTest.kt`는 취소 요청 이름과 profile-ID 이름 제외를 검사하도록 추가했습니다. Gradle 재시도:

```sh
cd android
JAVA_HOME=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17 \
PATH=/workspace/scratch/b9b3117aeee5/work/toolchains/jdk17/bin:$PATH \
./gradlew :app:testDebugUnitTest :app:assembleDebug --stacktrace
```

결과는 다시 Gradle 8.13 다운로드의 `Network is unreachable`, 종료 코드 1입니다. 두 독립 Android 시험 파일과 취소 요청의 실제 WorkManager 적용은 미실행/미검증입니다. 취소 요청을 큐에 넣은 직후 실행 중인 오래된 작업이 실제로 종료되는지도 기기에서 확인하지 못했습니다.
