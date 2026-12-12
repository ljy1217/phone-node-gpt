# 새워커5 Android 앱·화면 점검

기준: `모바일1(2).zip` SHA-256 `d204c6173c6fcdc4cd5861cc9475a4e8a83e0fc0780da3d25b0a9d140f829989`  
점검 방식: 소스와 제출된 시험 기록 읽기 전용 검토. Android 빌드/설치/실기기 실행은 이 점검에서 실행하지 않음.

## 판정 요약

| 항목 | 판정 | 근거 |
|---|---|---|
| Android 앱 골격·런처·권한 | 부분 완료 | 단일 Activity가 실행되며 Manifest에는 INTERNET, ACCESS_NETWORK_STATE만 보임. |
| Gradle 의존성·모듈 연결 | 부분 완료 | core, Bitcoin, Solana-compatible, Ethereum이 연결됨. Alpenglow 최신 adapter는 Android build에 포함되지 않음. |
| 신규 공통 런타임 화면 흐름 | 부분 완료 | 프로필 가져오기/확인, 시작/중지, 상태 표시가 있으나 Ethereum 프로필은 현재 출처 정책 때문에 실제 시작이 막힘. Bitcoin·Solana 신규 플러그인도 등록되지 않음. |
| 백그라운드 작업 | 부분 완료·미검증 | WorkManager 15분 주기 요청과 취소 경로가 있음. Android OS 실행 시각·화면 꺼짐·Doze 동작은 실제 기기에서 검증되지 않음. |
| 측정·기록 UI | 부분 완료 | 실행별 배터리/온도/수신량/결과 저장과 텍스트 내보내기가 있음. 시간별·월별 화면/차트는 없음. |
| 완성된 초보자용 홈·기록·관리 화면 | 미완료 | 단일 스크롤 Activity와 숨겨진 고급/이전 시험 설정뿐임. 하단 탐색 및 별도 기록·관리 화면 없음. |
| APK 및 Android 시험 | 미검증 | Gradle wrapper가 다운로드 단계에서 실패. Android compile, unit test, APK assembly가 시작되지 않음. |
| 저전력·화면 꺼짐 성능 | 미검증 | 코드상 예약 조건만 있음. 전력·누락·발열에 대한 24/72/168시간 기기 결과 없음. |

## 코드에서 확인한 내용

### 구성과 체인 모듈

- `android/app/build.gradle.kts:6-18`: compileSdk 35, minSdk 26, targetSdk 35, Java 17 설정.
- `android/app/build.gradle.kts:21-31`: core, Bitcoin PoW, Solana-compatible, Ethereum adapter가 의존성에 있음.
- `android/settings.gradle.kts:12-17`: Android 빌드 모듈 목록에도 Bitcoin, Solana-compatible, Ethereum이 포함됨. `solana-alpenglow` 모듈은 포함되지 않음. 따라서 Alpenglow 최신 검증 경로를 APK 기능이라고 볼 근거가 없음.
- `android/app/src/main/AndroidManifest.xml:1-12`: 런처 Activity는 `StatusActivity`; 권한은 INTERNET 및 ACCESS_NETWORK_STATE 두 개. cleartext traffic false, allowBackup false.
- `android/app/src/main/java/.../MobileNodeController.kt:38-54`: registry 객체는 플러그인과 증거 전송이 있어야 실행 가능. `:68-80`의 lazy binding은 현재 EthereumMobilePlugin과 HTTP transport를 기본 설치함. 파일 상단 주석의 “Production starts empty” 표현은 현재 동작과 불일치함.

### 화면 및 사용 흐름

- `StatusActivity.kt:58-126`: 흰색/연보라 톤의 한 화면에 제목, 체인 상태, 시작·중지·프로필 가져오기, 상태 카드가 세로로 배치됨.
- `StatusActivity.kt:108-176`: 체인 라디오 버튼, Bitcoin/Ethereum/Solana 설정, 기록 내보내기, 키 증명 내보내기, 이전 시험 예약은 숨겨진 “고급 설정 / 이전 시험 도구” 아래에 같이 있음.
- 별도 홈·기록·관리 화면, 하단 메뉴, 검증 이력 탐색/시간별 그래프는 코드에서 확인되지 않음.
- `StatusActivity.kt:253-285`: JSON 프로필은 Android 문서 선택기로 가져오고 2 MiB 상한 및 명시 확인 대화상자를 거침.
- `StatusActivity.kt:274-284`: 확인 대화상자는 출처 운영자 표시가 사용자 제공임을 경고함.
- `NodeProfileStore.kt:65-73`: 가져온 profile은 embedded trust flag를 무시하고 trustConfirmed=false, source assurance=USER_DECLARED로 강등.
- `EthereumMobilePlugin.kt:12-24`: Ethereum source policy는 성공 출처 2개뿐 아니라 CONFIGURED_REGISTRY 운영자 그룹 2개와 네트워크 그룹 2개를 요구.
- `MobileNodeController.kt:96-106`: 위 그룹이 구성되지 않으면 WorkManager 예약 전 거부함. 가져온 모든 profile은 USER_DECLARED이므로 현재 사용자 프로필 가져오기 흐름만으로는 이 정책을 만족시킬 수 없음. trusted registry/profile 발급·선택 UI도 확인되지 않음.
- `StatusActivity.kt:332-367`: 상태는 화면 진입/사용자 액션 때 갱신. Worker가 상태를 갱신해도 화면에 주기적으로 구독/refresh하는 코드가 없어, 화면이 열린 채 실행 중 상태가 즉시 바뀐다고 보장되지 않음.
- `StatusActivity.kt:354-365`: 최근 실행, 확정 위치, 일일 횟수·수신 바이트·관측 배터리 변화는 실제 저장값 표시. 다만 추가 배터리 사용률이나 대조군 대비 소모량으로 측정한 값은 아님.
- `StatusActivity.kt:225-240`: `requestImmediateCheck()`는 함수가 있으나 이 Activity에서 호출하는 버튼/호출처를 찾지 못함. 현재 코드상 dead path로 보임.

### Worker와 저전력 경계

- `StatusActivity.kt:387-397`: 신규 모바일 런타임은 Network CONNECTED 및 battery-not-low 조건으로 15분 periodic request를 예약. 정확히 15분마다 실행된다는 보장은 아니며 OS가 지연/건너뛸 수 있음.
- `StatusActivity.kt:399-407`: 중지는 현재 선택된 profile의 unique work를 취소.
- `NodeWorker.kt:30-45`: CoroutineWorker 종료 시 실행 task 및 RunControl을 취소하도록 연결.
- `NodeWorker.kt:133-167`: 신규 runtime은 profile 확인, registry lookup, guarded budget 실행.
- `NodeWorker.kt:47-129`: profile ID가 없는 legacy 경로는 별도 Bitcoin/Ethereum 실행을 유지; 솔라나 호환은 확인 불가로 종료. 두 경로가 공존하고, 고급 메뉴에도 이전 시험용 예약이 남아 있음.
- Worker가 실제 실행되는 동안 상태 화면의 실시간 갱신, 화면 꺼짐/Doze, 강제 종료 후 재개, 재부팅 후 복구 여부는 기기 시험 자료가 없음.

### 기록과 시험

- `MeasurementJournal.kt:15-24,30-64`: bounded AtomicFile journal에 시작/종료 시각, 배터리 시작/끝, 온도, 수신 바이트, 결과, 중단 사유를 저장하고 텍스트 공유 가능.
- `MeasurementJournal.kt:50-53`: 일일 지표는 각 실행의 batteryEndPercent−batteryStartPercent를 합산함. 이는 “앱으로 인한 추가 소비량”의 대조군 보정값이 아님.
- Android 시험 소스에는 `NodeStartFlowTest.kt`, `AndroidModuleTest.kt`가 존재하나, Gradle evidence에 따르면 실행되지 않음.
- `evidence/mobile1-android-gradle-attempt.log`: android wrapper가 Gradle 8.13을 받지 못해 Network is unreachable로 실패; Android compile/test/APK는 미실행. 로컬 android.jar도 없음.
- 설치 테스트, API 26 기기, Doze, 재부팅, 실제 source profile 실행은 모두 미검증.

## 감독관에게 권고하는 다음 작업

1. Android CI/SDK 환경에서 :app compile, unit test, assembleDebug를 먼저 실행하고 실패를 고친다.
2. 새 공통 runtime을 기본 단일 실행 경로로 정리하되, legacy 경로는 삭제 전 호출·설정·저장 의존을 추적한다. 지금은 즉시 삭제하면 안 됨.
3. Ethereum source registry가 마련되기 전에는 앱이 실행 불가 사유를 “운영자 registry 미설정”으로 표시하고 시작 버튼을 활성화하지 않도록 한다. 지금은 refresh의 enabled 조건이 source policy까지 확인하지 않아 사용자가 눌렀다가 거부됨.
4. Android 설정에서 Alpenglow를 지원한다고 노출하지 말고, adapter build inclusion/지원 범위를 명시한다.
5. 기록 화면을 별도 구현하기 전에 필요한 실제 측정 정의(특히 대조군 기반 추가 전력량)를 확정하고, 값을 “battery delta”와 “additional battery consumption”으로 구분한다.
6. 실기기에서 unplugged/screen-off 조건을 실제 수행하고 24h/72h/7d trace, battery/thermal/network/verification gaps를 확보하기 전에는 전력 합격을 표시하지 않는다.

