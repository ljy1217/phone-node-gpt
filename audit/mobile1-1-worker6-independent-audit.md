# 모바일1-1 새워커6 독립 감사

## 1. 기준판 무결성

- 기준 ZIP: `모바일1-독립기술실험01.zip`
- ZIP SHA-256: `eaff77632b4a2da85611f958f428890827131f13c9b4c70132aae8e5c4022680`
- ZIP 내부 기준판과 `mobile1-work-next/기준판/모바일1`, `mobile1-work-next/모바일1`, `mobile1-experiment-baseline/extracted/모바일1`을 경로별 SHA-256으로 대조했다. 모두 파일 123개가 일치하고 누락·추가·내용 불일치가 없었다.
- 구현 소스는 수정하지 않았다. 이 감사 문서만 작성했다.

## 2. 독립 실행 결과

| 범위 | 실행 | 결과 | 판정 한계 |
|---|---|---|---|
| 기준판 Ethereum/core 메인 소스 | Kotlin 2.0.21 직접 컴파일, JVM target 17 | 성공 | Gradle 빌드는 별도 미실시 |
| 기준판 Ethereum 테스트 | 테스트 소스 직접 컴파일 후 JUnit Platform 수동 실행 | 21/21 성공 | Gradle 테스트 task와 동일하다고 주장하지 않음 |
| Worker1 Bitcoin 실험 | Worker1·API·기준판 BitcoinHeader 및 테스트 직접 컴파일, JUnit 실행 | 3/3 성공 | 비교·성능 값은 JVM 실험값. C/C++ 비교·실기기 시험 없음 |
| Worker2 Ethereum 실험 | Worker2·API·기준판 core/Ethereum 소스를 Worker1/3/4와 함께 직접 컴파일 | 컴파일 성공 | Worker6은 CLI를 별도 실행하지 않음. 감독관의 직접 실행에서 `exactOutcomeEquality=true`였다는 결과를 전달받음. 이는 감독관 실행이며 Worker6 재실행 결과가 아님 |
| Worker3 전송 실험 | Worker3·API·테스트를 직접 재컴파일, JUnit 실행 | 최신 Worker3 11/11 성공; Worker1 3/3 + Worker4 5/5 포함 현재 시험군 총 19/19 성공 | 아래 네트워크 표 참조. 실제 수신 또는 BLS 검증 성공 증거 아님 |
| Worker4 JVM 스케줄러 실험 | Worker4·Worker1 의존·테스트를 직접 컴파일, JUnit 실행 | 위 전체 19/19에 포함, 통과 | 일정 묶음/지연은 모델. Android 실행·실제 wakeup·전력 측정 아님 |
| Android 앱/APK | Worker5는 wrapper 빌드 시도 | **미실시**: Gradle 8.13 다운로드에서 `Network is unreachable`; SDK/`android.jar` 부재 | 앱 빌드·Robolectric·설치·실행 미검증 |
| WorkManager probe | Android 전용 소스 검토 | **미실시**: Android SDK/WorkManager/기기 없음 | 미컴파일·미통합·미실행 |
| 공개 Beacon API | Worker3 기록의 시도 | **미실시(연결 실패)**: curl 5초 timeout, HTTP 000, 0 bytes | 라이브 응답·실제 서버 특성 확인 안 됨 |
| 실기기 전력 | 폰 시험 | **미실시** | 24h/72h/7일 추가 배터리 1%/0.5% 목표 판정 불가 |

독립 직접 컴파일 명령은 Kotlin compiler embeddable 2.0.21을 `work/local-m2`에서 사용했다. 테스트는 JUnit 5.11.3 API/Engine과 Platform Launcher를 이용한 수동 JVM 실행이었다. 테스트 경로/fixture 불일치로 생기는 오판을 피하도록 각 테스트에 기준판 fixture root를 전달했다. Gradle Wrapper는 기준판 명령 `./gradlew :adapters:ethereum-sync-committee:test`에서 Gradle 8.10.2 다운로드를 시도하다 `java.net.SocketException: Network is unreachable`로 멈췄다.

Worker2에 대한 사전 보고에는 `verifiedFinality` 자료형 불일치라는 주장이 있었으나, 이는 오독으로 정정한다. 해당 심볼은 기준판 `EthereumLightClient.kt`에 있으며 `(source, update)` 튜플의 `update.finalizedHeader` 접근이 일관된다. 기준판 메인 소스 및 테스트의 직접 컴파일과 21개 테스트가 모두 통과했다. Worker2 실험도 직접 컴파일됐다.

## 3. 코드 및 증거 검토

### Worker1 — Bitcoin proof 연산

- 기준판 Bitcoin header verifier를 입력 검증 기준으로 사용하며, 기존 경로와 후보 기법들이 동일 accept/reject 결론을 비교한다.
- 시험에서 기존 경로의 proof operation 수 4,048과 해시 재사용 후보의 2,023을 고정 확인했다. 변조 체크포인트에서 모든 방식이 거부하는 시험도 있다.
- 이는 지정된 Bitcoin fixture와 JVM의 연산 카운터 결과다. 하루 배터리 절감, CPU 실제 전력, 체인 재구성/장기 재시작 실기기 시험, 네이티브(C/C++) 우수성은 입증하지 않는다.

### Worker2 — Ethereum SSZ 실험

- 보존된 Ethereum light-client 검증 코드와 세 실제 메인넷 update fixture 기반의 비교다. Worker2 자체 소스는 직접 컴파일됐다.
- 감독관이 실행한 비교에서 결과 동등성이 참이었다는 점은 확인 경로를 구분해 기록한다. Worker6은 같은 CLI를 다시 실행하지 않았다.
- 기존 실시간 Beacon API 수신 경로의 동작을 증명하는 결과는 아니다. 라이브 bootstrap/finality, 키 변경 및 Android API 26 성능은 미검증이다.

### Worker3 — 통신 실험 및 HTTP 경계

- transport 비교는 세 저장 fixture를 모의 응답으로 재생한다. 기존 BLS verifier를 다시 수행하지 않으며 `proofOperations=0`이다. 따라서 이 실험만으로 “전송 후 단말에서 BLS 검증 성공”을 입증하지 않는다.
- 테스트는 timeout, 429/503, 불일치, 변조 등의 모의 상황을 다룬다. 실제 beacon endpoint 시도는 timeout/HTTP 000/0 bytes로 기록돼 있고 성공 응답은 없다.
- `BoundedHttpTransport`에는 `HttpURLConnection`, redirect off, read/connect timeout, wire/decoded byte limits, 429/503 bounded retry가 코드에 있다. Android API 26에서 실제 컴파일·실행된 것은 아니다.
- `BeaconEndpointPair`는 HTTPS와 서로 다른 host를 요구하고, Worker3 후속 변경에서 공개 `get(url)`도 직접 URL의 HTTPS scheme을 확인하도록 고쳤다. 신규 시험 `transport rejects plain http even when called directly`를 포함해 11개가 통과했다. 운영자 소유권은 인증하지 않으므로 서로 다른 host만으로 운영자 독립성이 증명되지는 않는다.
- 전송량·지연·CPU/heap 일부는 모의/추정값이다. 실제 HTTP 공개 소스 두 곳의 수신량과 통신비용으로 해석하면 안 된다.

### Worker4 — 저전력 스케줄링

- JVM 시험은 네 스케줄 방식에서 같은 Bitcoin proof 수·결론을 비교하며 5개 시험이 통과했다. 증명 연산은 호출되지만 스케줄 지연·호출/통신 부담은 시뮬레이션이다.
- WorkManager용 `AndroidSchedulerProbe.kt`는 `android-runtime/` 별도 디렉터리에 있다. README가 별도 Android host에 수동 통합하도록 안내한다. 현재 Gradle 설정의 JVM `worker4-scheduler` source set에는 이 디렉터리가 포함되지 않으며, 실험 앱도 실제 Android WorkManager를 실행하지 않는다.
- 그러므로 실제 OS wakeup 감소, 화면 꺼짐/미충전 운용, Android에서의 검증 최신성, 배터리 절감은 전부 미검증이다.

### Worker5 — 실험 앱

- 앱 소스는 다섯 `MobileExperiment` service provider를 `ServiceLoader`로 열거하고, 전체 비교/단일 실행 버튼으로 호출하는 연결을 갖춘다. Android 설정에는 `minSdk=26`이 쓰여 있다.
- 화면 안내는 fixture 기반 오프라인 실험실이라고 명시하며, 앱은 노드 검증 운영 앱이 아니다. `ServiceLoader` 병합 설정은 추가됐지만 APK를 만들거나 provider가 실제 APK에서 검색되는지 검증하지 못했다.
- Android 소스 컴파일, minSdk 26 실행 호환, 앱 테스트, APK 생성/설치/화면 실행, 키 증명은 미검증 또는 미구현이다.

## 4. 보안·비교 공정성 체크 결과

- [x] 기준판 해시 대조
- [x] 기준판 Ethereum production JVM 소스 직접 컴파일 및 기존 검증기 테스트
- [x] Worker1/3/4 JVM 실험 및 해당 테스트 독립 컴파일/실행 (19/19; HTTPS 변경 이후 Worker3 11/11 재실행)
- [x] mock/fixture와 live-network 증거를 분리
- [x] Android/API26·APK·실기기·배터리 미실시 상태를 구분
- [ ] 모든 후보를 Android API 26 기기에서 동일한 데이터/CPU/메모리 조건으로 비교
- [ ] 두 실제 beacon 운영자의 독립 소유·실시간 응답 대조
- [ ] 하루 1% 미만 또는 0.5% 미만 배터리 실측
- [ ] 키 attestation 및 APK 설치/실행 검증

실험 구현은 동일 fixture와 accept/reject 동등성을 확인하는 데 초점을 둔다. 성능 카운터는 모듈마다 측정 경계와 의미가 같다고 간주하지 않았다. 결과 요약의 숫자를 실제 Android 절감률로 전환하지 않았다.

## 5. 최종 독립 판정

**독립 JVM 실험 산출물은 부분 검증됨. 제품 출시 또는 모바일1 최종 합격으로 판정할 수 없음.** 기준판은 보존됐고 Worker1/3/4 독립 JVM 시험과 기준판 Ethereum 테스트는 통과했다. 그러나 APK·Android API 26·실시간 공개 네트워크 검증·키 증명·실기기 배터리 측정은 미실시다. 특히 하루 추가 배터리 1% 미만 조건은 근거가 없으므로 미달/판정불가로 남긴다.
