# 모바일1-1 개발·시험 보고서

작성일: 2026-12-10 (KST)  
기준판: `모바일1-독립기술실험01.zip` (SHA-256 `eaff77632b4a2da85611f958f428890827131f13c9b4c70132aae8e5c4022680`)

## 결과 요약

이번 판에서는 비트코인 해시 재사용 후보, 이더리움 SSZ 비교 실험, 주입형 제한 HTTP 전송기와 모의 통신 비교, Android WorkManager 계측 프로브, 실험 선택 앱 연결을 개발·점검했다. 기준판은 수정하지 않았고 실험 공간에서만 작업했다.

최종 제품 합격 완성도는 **약 15%**로 본다. 저장 벡터/JVM 시험과 일부 실험 코드는 확보했지만, 실시간 공개 체인 증거 검증, 빌드된 APK, Android 기기 동작, 24시간·72시간·7일 시험, 하루 추가 배터리 1% 미만 실측은 아직 확보하지 못했다. 이 수치는 제품 합격 조건 기준이며, 실험 코드가 작성된 비율을 뜻하지 않는다.

## 구현·시험 결과

| 분야 | 구현·결과 | 감독관 판단 |
|---|---|---|
| 비트코인 해시 | 저장된 메인넷 헤더 2,023개에서 기준 경로 4,048 SHA-256d, 후보 세 방식 각각 2,023. 정상·체크포인트/헤더 변조·누락·재구성 splice·두 구간 재시작 결과 일치. 20회 JVM 표본에서 결과 digest 일치. | 연산 수 절반은 이 입력 경로에 한정해 확인. 시간·CPU·힙 수치는 호스트 JVM 표본이고 기기 효율 증거가 아님. 운영 코드에 승격하지 않음. C 비교, Android 및 전체 fork-choice 시험 미실시. |
| 이더리움 SSZ/BLS | 기존 메인넷 update 3개, 분기 양성/변조 72 확인에서 36 수락·36 거부. 기준·후보 digest 일치. 로컬 Kotlin 직접 실행 완료. | baseline SHA 호출은 고정 fixture 구조로 계산한 추정치이고 후보는 계측치다. BLS는 각 timed 후보 실행에서 제외되어 전체 비용의 공정 비교가 아님. 최신성·실시간 bootstrap/finality 및 Android API 26 미검증. 운영 채택 보류. |
| 통신 | `HttpURLConnection` 기반 주입형 GET 구현. 리다이렉트 비활성화, wire/decoded 크기 상한, 타임아웃, 429/503의 1·2·4초 재시도, HTTPS·서로 다른 호스트를 요구하는 endpoint pair를 코드에 구현. 직접 HTTP 호출 거부도 추가 시험. 네 mock 전송 방식 비교 및 변조·불일치·timeout·429·503 시험. | 최신 코드로 독립 Kotlin/JVM 컴파일, JUnit 11/11 통과. Gradle 테스트 미실시. 압축 mock 입력은 712,548→374,714 bytes. 공개 API 실제 시도는 5초 후 timeout, HTTP 000/0 bytes. 운영자 소유 독립성 인증, 실전 송수신·BLS 통합·기기 통신비는 미검증. |
| 스케줄러 | JVM에서 동일한 Bitcoin 증명 횟수를 유지하는 네 정책 비교. 별도 API 26+ WorkManager 프로브를 추가해 worker 횟수, 지연, CPU, PSS, UID traffic 및 기기 제공 시 charge counter 기록 경로를 작성. | JVM 모형 4/4 결과 일치. WorkManager 코드는 SDK 부재로 미컴파일·미실행. OS 깨우기·배터리 절감이 입증되지 않아 운영 채택 보류. |
| 실험 앱 | minSdk 26 선택 앱에 다섯 suite dependency와 ServiceLoader 리소스 병합 설정을 두고 각 실험 호출을 연결. | Gradle 8.13 내려받기가 `Network is unreachable`로 중단되고 Android SDK/android.jar가 없어 앱 테스트·APK 생성·설치 미실시. 실제 키 증명 기능도 미구현. |
| 독립 감사 | 기준판 ZIP과 추출 파일 123개 경로별 SHA-256 대조, 원본 Ethereum core/adapter를 Kotlin 직접 컴파일하고 JUnit 21/21 수동 실행. 최신 실험 점검 결과는 감사 부록에 기록. | 기준판과 작업 파일 변경 없음. 직접 컴파일/JUnit은 Gradle 빌드 성공과 같지 않음. |

## 변경·보존 범위

- 변경 코드는 `experiments/mobile1-independent-lab/`와 `experiments/worker4-scheduler/` 아래에만 있다.
- `기준판/모바일1/`은 기준 ZIP의 123개 파일과 경로·내용 해시가 모두 일치한다.
- 기존 production/core/app 코드는 이 작업에서 교체하지 않았다. 실험에서 우수성이 확인되지 않았거나 Android/네트워크/기기 검증이 막힌 후보를 최종 프로그램에 넣지 않았다.
- Worker2의 별도 코드 변경은 없었다. 다만 독립 재실행한 Worker2 CLI는 Kotlin 컴파일 후 `exactOutcomeEquality=true`를 출력했다. Worker2의 잘못된 사전 `verifiedFinality` 오류 보고는 기준판 소스와 대조해 오류로 판정했다.
- 파일별 변경 목록은 `파일변경목록.txt`, 새워커6 독립 검사 결과는 `audit/mobile1-1-worker6-independent-audit.md`를 참조한다.

## 시험 명령과 제한

- Worker1: Kotlin 2.0.21 직접 컴파일 및 `Worker1ProofSelfTestKt` 실행. 결과 `valid=4/4`, checkpoint 변조·header 변조·누락·reorg splice 각 4/4 거부, 두 restart batch 8/8. 감독관이 별도 `/tmp` 출력 경로로 같은 compile/selftest를 다시 실행해 같은 요약을 확인했다.
- Worker2: `bash experiments/mobile1-independent-lab/worker2-ethereum/run.sh` 실행. Kotlin 컴파일 성공(비-null 단언 cast 경고 2개), `exactOutcomeEquality=true`. 이 실행은 저장 fixture이고 실시간 증거가 아니다.
- Worker3: 최신 HTTPS 전용 수정 포함 수동 Kotlin/JVM 테스트 11/11 통과(Gradle 미실시). Worker1·Worker3·Worker4 테스트 합계 19/19. mock comparison 결과와 실제 HTTP 시도 로그는 Worker3 결과 폴더에 있다.
- Worker4: JVM 실행 4정책 모두 같은 3개 증명과 12,144 SHA-256d를 수행했고 `batteryBenefit=NOT_MEASURED`. Android WorkManager 소스는 컴파일되지 않았다.
- 앱/전체 Gradle: `./gradlew :app:testDebugUnitTest :app:assembleDebug` 및 모듈 Gradle 작업은 wrapper distribution 다운로드 단계에서 네트워크 차단. Android SDK도 부재.
- 공개 Beacon API: 실제 curl 요청은 연결 시간 초과, HTTP 000/0 bytes. 원시 결과는 `experiments/mobile1-independent-lab/worker3-transport/results/public-beacon-api-live-attempt.log`에 보존했다. 검증할 응답을 얻지 못해 실시간 검증은 미실시.
- 실기기: API 26 폰, 화면 꺼짐/미충전, 배터리, 발열, 24시간·72시간·7일 시험 모두 미실시.

## 채택 결정 및 다음 게이트

현 단계에서 시험용으로 유지할 만한 결과는 비트코인 저장 벡터에서 hash 결과를 재사용해 동일 검증 결과와 절반의 SHA-256d 호출을 낸 후보뿐이다. 이 후보도 실제 휴대폰의 정확성·성능·배터리와 Bitcoin reorg 전체 동작을 확인하기 전에는 production 교체 대상으로 승인하지 않는다. 이더리움·통신·스케줄러 후보는 전체 비용, 실제 API, Android 런타임 중 적어도 하나가 미검증이므로 채택하지 않는다.

다음 단계의 필수 게이트는 Android SDK/Gradle이 있는 빌드 환경에서 전체 앱 시험과 APK 생성을 완료하고, Android API 26 이상 기기에서 각 실험을 실행한 다음, 독립적인 공개 출처 2곳으로 증거를 받아 검증하고 동일 휴대폰 대조 조건으로 24시간·72시간·7일 배터리·온도·통신·검증 지연을 기록하는 것이다. 이 게이트를 통과하기 전에는 출시 가능 또는 초저전력 합격으로 표현할 수 없다.
