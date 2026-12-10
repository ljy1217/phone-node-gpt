# 모바일1 독립 실험 검증 보고서 · 새워커6

검증 시점: 2026-12-10 (KST)  
기준 원본: `모바일1-통합개발.zip`  
원본 SHA-256: `57719dd0fdb4ac97346b6ad1242c0fca4a689e60f09bb97742301e0d945a67f3`

## 판정 요약

| 영역 | 독립 검증 | 판정 범위 |
|---|---|---|
| 새워커1 비트코인 해시 | Kotlin 컴파일, CLI 정상·변조, JUnit 3/3 통과 | 보존된 메인넷 헤더 벡터의 오프라인 검증 동등성만 확인 |
| 새워커2 이더리움 SSZ | Kotlin 컴파일, 3회 반복 CLI 비교 완료 | 72개 분기 확인, BLS/검증 오라클 결과 일치. baseline hash count 정적 추정 |
| 새워커3 전송 모형 | Kotlin 컴파일, 6개 시나리오, JUnit 6/6 통과 | 최종 `staged-sequential` 포함. 고정 응답 모형이며 BLS/실제 네트워크 미검증 |
| 새워커4 스케줄러 | Kotlin 컴파일, JUnit 5/5 통과 | 매 작업에서 실제 비트코인 증명 검증 실행. OS 작업 예약·네트워크·전력은 모형 |
| 감독관 결합 실험 | 독립 Kotlin 컴파일, JUnit 3/3 통과 | 실제 비트코인 proof와 ETH mock transport 두 suite를 순차 실행. 프로덕션 cross-chain 연결 아님 |
| 새워커5 실험 앱 | 코드/시험 파일 존재. Android 빌드 및 APK 미실시 | Gradle 다운로드 차단 및 Android SDK 부재 |
| 휴대폰·배터리 | 미실시 | 실기기·전력계 시험 자료 없음 |

어느 결과도 하루 추가 배터리 1% 미만, 실제 백그라운드 지속 실행, 범용 체인 호환성 또는 출시 준비를 증명하지 않는다. 이번 실험은 독립 검증 실험실의 일부 모듈을 JVM에서 교차 점검한 것이다. 기존 앱이나 공통 엔진에는 변경을 가하지 않았다.

## 기준과 재현 방법

실험 입력은 보존된 아카이브에서 추출한 `모바일1/test-vectors`의 벡터다. Kotlin 컴파일과 JUnit 실행에는 제공된 로컬 Kotlin 2.0.21 컴파일러·의존성을 사용하고, 산출물은 `/tmp`에 격리했다. 시스템 Gradle은 사용할 수 없었고, Wrapper가 Gradle 8.10.2를 받으려다 `java.net.SocketException: Network is unreachable`로 실패했다. 따라서 Gradle task 성공이나 Android 빌드는 보고하지 않는다.

보존된 비트코인 벡터에는 높이 836640–838662의 2,023개 헤더가 있고, 이더리움에는 기간 1929–1931의 실제 저장 update 3개가 있다. 이더리움 bootstrap/finality 실시간 응답 묶음은 없다.

## 새워커1 · 비트코인 해시 방식 비교

API, Worker1 코드, 보존된 `BitcoinHeader.kt`를 Kotlin CLI로 컴파일했다. Worker1 테스트를 로컬 JUnit Platform으로 실행해 3개 중 3개가 통과했다. 별도 CLI 실행에서도 정상 벡터는 네 방식 모두 수락했고, 체크포인트를 변조한 입력은 네 방식 모두 거부했다. 각 실행에서 결과 digest가 같았다.

| 방식 | 동일 입력에서 SHA-256d 연산 수 | 정상 벡터 |
|---|---:|---|
| 기존 BitcoinPowVerifier | 4,048 | 수락 |
| 파싱 해시 재사용 | 2,023 | 수락 |
| 재사용 digest·버퍼 | 2,023 | 수락 |
| 최대 4개 병렬 해시 | 2,023 | 수락 |

변조 실행은 모든 방식에서 거부됐다. 이 연산 수는 해당 저장 벡터의 계산 경로 수이며, 휴대폰의 시간·배터리 개선을 뜻하지 않는다. 1회 JVM 표본의 CPU 지표는 `null`이었다. 힙 값은 JVM 사용 힙의 대략적인 고수위 표본이다.

## 새워커2 · 이더리움 SSZ 비교

최신 Worker2를 기준판 복사본과 함께 독립 컴파일한 뒤 3회 반복 CLI 비교를 실행했다. 네 방식 모두 digest `7570a5cb9745975b6437bd1d740fc41b08b689212238972a67509d9042d2cb48`로 일치했다. 방식별 72개 확인 중 유효 execution/state 분기 36개는 수락되고, 36개 변조 분기는 거부됐다. quorum 및 BLS 결과도 생산용 검증기 오라클과 일치했다. `freshnessWithinLimit=false`로 남아 있어 최신성 검증은 미실시다.

독립 실행 CSV의 원시 표본은 아래와 같다. CPU/시간/힙은 호스트 JVM이고 바이트는 읽은 fixture 파일 크기다.

| 방식 | 확인 | 수락/거부 | SHA 연산 수 | fixture bytes | CPU ns | wall ns | peak heap bytes |
|---|---:|---:|---:|---:|---:|---:|---:|
| production-baseline | 72 | 36/36 | 11,070 | 1,068,822 | 48,002,472 | 48,010,833 | 229,669,936 |
| sha-pair-no-concat | 72 | 36/36 | 10,368 | 1,068,822 | 28,537,745 | 28,302,192 | 51,521,792 |
| preallocated-tree-branch | 72 | 36/36 | 10,368 | 1,068,822 | 26,591,590 | 26,348,271 | 76,687,616 |
| parallel-committee-roots | 72 | 36/36 | 10,368 | 1,068,822 | 11,894,584 | 34,435,576 | 109,193,472 |

Baseline SHA 연산 수는 생산 코드에서 직접 계측하지 못해 고정 Fulu fixture 구조에서 1,230회/fixture/trial로 계산했다. 후보 수는 독립 SSZ 구현의 호출 카운터다. 이 JVM 표본에서는 후보 호출 수가 baseline 추정치보다 6.3% 적었지만, baseline은 정적 추정이고 후보는 직접 계수한 값이어서 근사 비교다. 단일 실행의 CPU·wall·heap 숫자는 JIT와 heap sampler 영향을 받으며 휴대폰 효율이나 에너지 절감의 근거가 아니다. BLS 오라클 검증은 후보 측정 반복 밖에서 수행되어 후보 CPU/wall 값에 BLS 비용이 포함되지 않는다. `bytesReceived`는 네트워크가 아니라 fixture 파일 크기다.

빌드 설정은 Worker2가 `MobileRuntime.kt`, `Protocol.kt`, Ethereum 생산 어댑터 소스를 source set에 추가하고 Bouncy Castle 1.85를 의존성으로 선언한다. 앱은 Worker2 프로젝트에 의존한다. 기준 ZIP을 `mobile1-work-next/기준판/모바일1`에 추출한 복사본과 기본 fixture 추출본의 파일 트리를 비교해 차이가 없음을 확인했다. Android 빌드가 실행되지 않아 transitive packaging 및 API 26 runtime 호환성은 미검증이다. Worker2에는 별도 JUnit 테스트가 없고 CLI 비교만 실행했다.

## 새워커3 · 증거 전송 방식 모형

API 및 최신 Worker3를 Kotlin CLI로 컴파일하고 보존된 ETH fixture로 실행했다. 최신 Worker3 main/test 소스를 독립 Kotlin 컴파일하고 JUnit 6개 중 6개가 통과했다. staged malformed 응답 계수 edge test도 이 실행에 포함했다. 최종 방식은 `plain-sequential`(baseline), `gzip-sequential`, `plain-parallel`, `staged-sequential`이다. 정상, 변조, 출처 불일치, timeout, 429, 503 모드를 별도로 실행했고 각 방식 사이 결과가 같았다.

- 정상: 네 방식 모두 3/3 수락.
- 변조·출처 불일치·timeout: 네 방식 모두 3/3 거부.
- 429·503: 네 방식 모두 첫 실패 후 재시도하여 3/3 수락; 두 출처 × 세 fixture 기준 재시도 6회.
- gzip 모형: fixture 응답 mock 바이트 712,548 → 374,714로 감소. 약 47.4% 감소는 인코딩된 파일 크기 차이만 뜻한다.

코드는 결과 근거를 canonical JSON 바이트 비교라고 명시하며 BLS 검증을 다시 하지 않는다. 네트워크 호출도 없다. 429/503은 첫 응답 후 재시도 1회를 모델링하며 backoff 간격은 없다. 한 운영자만 실패하는 시험도 없다. `staged-sequential`은 현재 시험한 정상/변조/출처불일치 입력에서 다른 방식과 같이 두 출처 요청을 모두 수행해 mock byte 절감이 확인되지 않았다. 이번 보완에서 잘못된 JSON 첫 응답 경로의 수신 바이트 누락을 수정했고 직접 edge harness가 `logicalRequests=1`, `bytesSent=91`, `bytesReceived=1`을 확인했다. 따라서 이 결과는 실제 API 전송, 운영자 독립성, 실네트워크 통신량 또는 검증 정확성 증거가 아니다.

## 새워커4 · 스케줄러 전략 비교

Worker4 및 Worker1 의존 코드를 Kotlin CLI로 컴파일하고 Worker4 JUnit 5개를 실행해 5/5 통과했다. 각 모델 작업은 실제 저장된 비트코인 메인넷 헤더 fixture를 기존 검증기로 처리했다. 테스트에서 `none`과 변조 체크포인트 모두 네 전략의 수락·거부 결과가 같고 검증 횟수와 SHA 연산 수가 같음을 확인했다. freshness 경계 초과를 실패로 보고하는 테스트도 통과했다.

스케줄 간격·OS 지연·실행 시각은 코드가 생성한 모형이다. 실제 Android WorkManager/JobScheduler 실행, 기기 깨우기, 화면 꺼짐 상태, 네트워크 왕복과 전력은 측정하지 않았다. 작업 호출 수가 줄어든다고 Android wakeup이나 배터리 사용량이 줄었다고 결론 내릴 수 없다.

## 감독관 결합 실험 · 비트코인 proof + ETH 전송 모형

결합 모듈과 테스트를 독립 Kotlin CLI로 컴파일해 JUnit 3개 중 3개가 통과했다. 정상 비교에서 네 조합 모두 동일한 결합 결과를 냈다. 테스트는 비트코인 쪽의 실제 저장 메인넷 증명과 Ethereum 쪽의 gzip/plain JSON fixture 모형 결과를 각각 비교한다. `tamper`는 비트코인 체크포인트를 바꾸고, `source-mismatch`는 ETH fixture 두 사본을 다르게 해 두 구성요소가 각각 실패하는지 확인한다.

이 결과의 결합은 두 오프라인 suite를 차례로 호출해 결과를 붙인 것이다. 하나의 런타임 엔진이 두 체인을 통합 검증하거나 실제 네트워크에서 운영자 두 곳에 연결한 결과가 아니다. mock gzip 바이트가 줄어드는 것을 실제 통신량/전력 감소로 해석하지 않는다.

## 새워커5 · 앱 및 실기기

실험 선택 앱 코드와 UI 모델 테스트 소스가 존재한다. Worker5가 보고한 Gradle 실행은 Gradle 8.13 다운로드가 네트워크 차단으로 멈췄고 Android SDK도 없어서 테스트 및 APK 생성은 미실시다. Worker6은 앱을 설치하거나 Android 테스트를 실행하지 못했다.

실제 Android API 26 이상 기기 시험, 화면 꺼짐 및 비충전 연속 운전, 24시간·72시간·7일 기록, 동일 기기 대조 전력 측정은 모두 미실시다. 배터리 소모율·온도·통신량의 실기기 결과는 없다.

## 독립 판단과 남은 게이트

- Worker1: 벡터 범위 내 수학 결과 동등성은 통과. 휴대폰 자원 절감이나 안전한 production 교체의 근거는 아직 없다.
- Worker2: 세 저장 업데이트에 대한 execution/state branch·quorum·BLS 오라클 정합은 통과. SHA 연산수는 baseline 정적 추정과 후보 실측을 대조한 JVM 실험 범위로 한정한다. Android 런타임은 미검증이다.
- Worker3: mock transport의 양성·실패 분기 테스트는 통과. 실제 네트워크나 BLS를 확인한 것이 아니다.
- Worker4: 동일 증명 작업을 유지한 스케줄 모형 테스트는 통과. OS 실행 및 에너지 절감 근거가 없다.
- 감독관 결합 suite: 저장 BTC 증명과 ETH mock transport의 결과 보존 테스트는 통과. 실제 cross-chain 통합은 아니다.
- 앱은 Android 빌드 및 설치 미검증이다. 본 검증에서 APK는 만들지 않았다.
- 최종 핵심 합격 조건인 실제 휴대폰 독립 검증, 하루 추가 배터리 1% 미만, 장기 운용과 보안 검수는 모두 미달성/미실시로 남는다.
