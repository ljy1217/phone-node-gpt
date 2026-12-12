# 모바일1 · 공용 휴대폰 검증 노드

모바일1은 휴대폰에서 공개 체인 증거를 직접 검증하는 별도 프로젝트입니다. 블록 생성·합의 투표를 하지 않고, 우리 서버를 요구하지 않습니다. 사용자가 설정한 공개 HTTPS 출처에서 자료를 받고, 검증에 성공한 경우에만 로컬 체크포인트와 서명 기록을 갱신합니다.

## 프로젝트 범위

- `core/`: 체인 중립 증거 인터페이스와 검증 엔진
- `adapters/bitcoin-pow/`: 두 출처 Bitcoin 헤더·작업증명 확인
- `adapters/ethereum-sync-committee/`: Beacon API light-client bootstrap/update/finality 검증
- `adapters/solana-alpenglow/`: Solana Alpenglow fast-finalization 증거를 검사하는 어댑터
- `android/`: Android 앱, 실행 예약, 기기 내 측정 기록, 하드웨어 키 증명 체인 내보내기
- `test-vectors/`: 저장된 공개 응답·거래 벡터

## 시험

JVM 프로젝트: `./gradlew test`

Android 앱: `cd android && ./gradlew testDebugUnitTest assembleDebug`

화면이 열려 있을 때 배터리 잔량과 기기 보고 배터리 온도를 1초마다 읽어 표시하며, 검증 작업 중에도 안전 조건을 반복 확인한다. 이 표시는 배경 체인 검증이 실시간으로 보장된다는 뜻이 아니다. 고정된 4시간·24시간·72시간·7일 검사 주기는 두지 않는다. 앱 추가 소모량의 목표는 하루 1% 미만이며, 충분한 실기기 계측이 끝나기 전에는 달성으로 표시하지 않는다. 0.5%/일은 도전 목표다. 프로필 가져오기는 신뢰 확인 절차이며, 등록되지 않은 검증 플러그인은 지원 체인으로 표시하지 않는다.

Build/JUnit 실행과 Android API 26 실기기 시험은 보고서에서 실제 실행 여부를 따로 확인합니다. Python 보조 스크립트 시험은 Kotlin/Android 시험을 대신하지 않습니다.

## 제한

실제 휴대폰에서의 배터리·발열 측정이 끝나기 전에는 1% 목표 달성으로 판정하지 않습니다. Ethereum bootstrap 실제 응답을 확보하지 못했거나 Beacon API가 응답하지 않으면 실시간 검증 성공으로 표시하지 않습니다. Android 키 증명 체인의 최종 신뢰 판정은 신뢰된 루트와 최신 폐기 목록을 가진 별도 검증 환경에서 해야 합니다.
