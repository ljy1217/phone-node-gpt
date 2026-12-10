# 모바일1 변경분 독립 최종 점검 — 최신 작업본

- 비교 기준: `/workspace/scratch/b9b3117aeee5/mobile1-baseline/extracted/모바일1`
- 검토 대상: `/workspace/scratch/b9b3117aeee5/mobile1-work-next/모바일1`의 기준 대비 변경 파일만 재확인.
- 검토 방식: 읽기 전용 diff 및 코드/시험 정적 검토. 소스 수정 없음.
- 판정: **정적 검토에서 이번 재시도 byte cap과 UI 문구 수정은 확인됨. Android 시험/빌드/APK 및 기기 시험은 아직 미실시라 출시 승인 판정은 보류.**

## 이번 재검토에서 해결 확인

### 1. Retry payload 누적 byte accounting 및 논리 요청 상한

`android/app/src/main/java/org/publicphoneverifier/android/HttpUrlConnectionEvidenceTransport.kt:34-35, 53-60`은 retry 응답 본문 누계를 `bytesAcrossAttempts`로 관리하고 최종 `EvidenceResponse.payloadBytesReceived`에 전달한다. 이어 `:54-58, 95-112`에서 각 재시도 response의 남은 논리 요청 상한(`request.maxResponseBytes - bytesAcrossAttempts`)을 계산하고 선언된 Content-Length 및 스트리밍 body에 적용한다. 각 수신 byte는 공통 `RunControl.recordReceived()`에도 계속 기록된다.

`android/app/src/test/java/org/publicphoneverifier/android/HttpUrlConnectionEvidenceTransportTest.kt:19-35`의 429 `busy`(4 bytes), 503 `down`(4), 200 `ok`(2) 사례는 총 10 bytes를 기대하도록 수정됐다. `:142-157`에는 요청 상한 5 bytes에서 3-byte retry error body 다음 3-byte success body를 받으려는 경우, 두 번째 body 수신 전에 남은 2-byte 상한으로 거부되는 `retryBodiesCannotExceedLogicalRequestResponseCap` 시험이 추가됐다. 따라서 앞서 확인했던 plugin tracker retry 누락과 per-logical-request retry cap 부재는 정적 코드 및 신규 시험으로 해결된 것으로 판단한다.

기존 redirect 비활성화 및 재시도 정책(429/503만, 최대 3회, 1/2/4초), 글로벌 attempt/receive budget 적용은 유지된다 (`HttpUrlConnectionEvidenceTransport.kt:37-50, 64-92, 115-120`). 이 시험들은 아직 Android Gradle 환경에서 실행되지 않았다.

### 2. UI의 readiness 안내

`android/app/src/main/java/org/publicphoneverifier/android/StatusActivity.kt:341-349`는 동일한 `MobileNodeController.preflight()` 결과를 start button enablement와 사전검사 표시에서 사용한다. 정책 통과 시 “정책 사전검사 통과”, “네트워크·배터리 상태에 따라 OS가 지연할 수 있음”, “화면 꺼짐 중 실행은 보장되지 않음”을 명시한다. 실제 예약 처리는 `startMobileNode()`에서 진행되고 (`:390-395`), 예약 여부와 실행 준비를 구분한다.

따라서 이전 버전의 “시작 준비 완료” 표현과 현재 network/battery readiness 표시 불일치는 최신 변경으로 해결된 것으로 판단한다. 실제 기기의 OS 지연 동작은 별도 실기기 시험이 필요하다.

### 3. 배터리 표시

`MeasurementJournal.kt:18-35, 62-85`, `StatusActivity.kt:366-368`, `docs/배터리측정절차.md`는 앱 추가 사용량을 `미측정`으로 표시하고 작업 전후 정수 잔량 변화는 앱 소비량이 아니라고 분리한다. 일별 전체 작업 횟수와 검증 완료 횟수도 분리되어 있다. 앞선 misleading 배터리 수치 표시는 수정됐다.

## 남은 미검증/미완료 사항

### P1 — Android 시험, 컴파일, APK 제작 미실시

이번 독립 점검에서는 `./gradlew testDebugUnitTest assembleDebug`를 실행하지 않았다. 기준 ZIP의 `evidence/mobile1-android-gradle-attempt.log`도 이전 시도가 Gradle 다운로드의 `Network is unreachable` 및 Android SDK 부재로 시험/APK 전에 중단됐다고 기록한다. 따라서 새 retry logical-cap 시험 및 UI 회귀시험 실행 결과, Android 앱 컴파일, APK 산출·설치 여부는 확인되지 않았다.

**필요 확인:** Android SDK와 Gradle 실행이 가능한 환경에서 `android/`의 `./gradlew testDebugUnitTest assembleDebug` 실행, 결과 로그와 APK 존재/설치 확인. 시험이 실행되기 전에는 통과 보고 불가.

### P1 — 신뢰 가능한 실제 출처 registry 및 독립 운영자 검증 부재

`EthereumMobilePlugin.kt:12-24`는 서로 다른 configured operator/network group을 요구한다. 가져온 프로필은 `NodeProfileStore.kt:65-73`에서 출처 assurance를 `USER_DECLARED`로 낮추며, `MobileNodeController.kt:96-106`은 configured registry group이 부족하면 실행을 막는다. 앱 기본 binding은 Ethereum plugin/transport를 설치하지만 검토된 출처 registry는 제공하지 않는다 (`android/app/src/main/java/org/publicphoneverifier/android/MobileNodeController.kt:67-79`). 따라서 임의의 operator label이 독립 운영자를 증명하지 않는다는 점은 fail-closed로 처리되지만, 실사용 가능한 검토·고정 registry 및 실제 서로 다른 운영자의 근거는 확인되지 않았다.

**필요 확인:** 출처 registry의 검토 주체/갱신 방식 및 각 endpoint의 실제 운영자·네트워크 그룹을 확인하고, 그 registry가 배포 앱에서 실제로 연결되는지 검증. 그 전까지 독립 출처 정책은 구현 가능한 검증 전제이지 실증 완료가 아니다.

### P1 — 추가 배터리 소비·화면 꺼짐·기기 연속 운용 실측 미실시

현 문서와 UI는 앱 추가 사용량을 미측정으로 표시한다. 24시간·72시간·7일 A/B 계측, 충전 없이 화면 꺼짐 상태의 실제 검증 수행, OS defer/누락, 발열·CPU·메모리·통신량, 일반 사용 영향에 대한 기기 결과는 제출된 근거에서 찾지 못했다. 정수 잔량 차이는 추가 앱 에너지로 환산하지 않는다.

**필요 확인:** 지원 대표 기기에서 앱 ON/OFF 반복 대조와 24h→72h→7d 실측 수행. 화면 꺼짐/Doze, 실제 `VERIFIED` 횟수, OS 지연·누락을 같은 로그에서 기록해야 한다. 하루 1% 미만은 이 시험 전까지 미입증.

### P2 — blocking HTTP read 취소는 즉시 disconnect하지 않음

`HttpUrlConnectionEvidenceTransport.kt:42-62`는 연결을 만들고 마지막에 disconnect하지만, active `RunControl.cancel()` 시 현재 connection을 끊는 callback을 등록하지 않는다. backoff 중 interruption은 처리하지만 (`:86-92`), header/body의 blocking read 중 cancel은 기본 read timeout(15초)까지 남을 수 있다 (`:10-15, 47-49, 95-112`). 신규 취소 시험은 backoff 중 취소만 다루며 (`HttpUrlConnectionEvidenceTransportTest.kt:83-103`), blocking read 취소는 미시험이다.

**필요 확인:** fake connection에서 response header/body read를 막은 채 cancellation을 호출해 `disconnect()` 호출과 반환 지연을 확인하는 시험. 즉시 취소를 보장하지 않는다면 timeout 기반 한계를 명시해야 한다.

## 시험 강도/회귀 상태 요약

- 이번 변경은 기존 시험을 삭제하지 않고 확장했다. MeasurementJournal 시험은 기존 v1 row 읽기와 잔량 의미 구분을 유지한다 (`AndroidModuleTest.kt:218-249`).
- Node start policy 기존 검사는 유지되며 enqueue 차단 및 UI 설명 시험이 추가됐다 (`NodeStartFlowTest.kt:95-137`).
- HTTP 테스트는 retry 횟수/지연/bytes, response cap, 논리 요청 누적 cap, redirect, backoff cancellation/deadline를 추가한다 (`HttpUrlConnectionEvidenceTransportTest.kt:19-157`).
- 위 시험은 정적으로만 검토했고 Gradle 시험 실행은 미실시다. 컴파일 가능성이나 실행 통과를 주장하지 않는다.

## 종합

최신 변경으로 retry 누적 byte accounting과 요청별 재시도 상한이 명시적으로 처리되고 시험 벡터가 추가됐다. UI도 정책 preflight와 OS 실행 지연/화면 꺼짐 비보장을 구분한다. 남은 오픈 차단 요소는 Android 시험·빌드·APK 미실시, 신뢰 가능한 실제 출처 registry 부재, 실기기 배터리/화면 꺼짐/연속 운용 결과 부재, blocking HTTP read cancellation 미시험이다.
