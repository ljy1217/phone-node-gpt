# 모바일1 빌드 안내

## 환경

- JDK 17 toolchain
- Android SDK Platform 35 및 Build Tools 35.0.0
- 프로젝트 Gradle wrapper 사용 (`./gradlew`)

## 확인 명령

저장소 루트에서 아래 기존 회귀시험과 debug APK 생성을 수행한다.

```sh
./gradlew --no-daemon test
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

Android 모듈은 `android/` 아래에 있으므로 repository root wrapper가 settings/module 구성을 읽는다. 빌드 출력 APK 경로는 `android/app/build/outputs/apk/debug/app-debug.apk`다.

APK를 만든 뒤 Android SDK Build Tools의 `apksigner verify --verbose --print-certs <apk>`와 `unzip -t <apk>`를 실행하고, SHA-256을 별도로 기록한다. 이 debug APK는 개발/시험용 서명본이며 릴리스 승인본이 아니다.

## 이번 작업 실행 상태

이 작업 환경에는 Android SDK와 설치된 Gradle이 없었다. wrapper는 `https://services.gradle.org/distributions/gradle-8.10.2-bin.zip` 다운로드를 시도했지만 네트워크 접근 거부(`Network is unreachable`)로 멈췄다. 따라서 위 시험 및 APK 빌드는 실행되지 않았으며, 해당 산출물을 만들었다고 간주하면 안 된다.
