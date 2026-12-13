# POND · 휴대폰 노드 검증자

POND는 휴대폰에서 공개 체인의 증거를 직접 확인하는 독립 Android 앱입니다. 블록 생성·합의 투표를 하지 않으며 POND 운영 서버를 요구하지 않습니다. 내부 기술 프로젝트 명칭은 Mobile1입니다.

## 프로젝트 범위

- `android/`: POND Android 앱과 사용자 화면
- `core/`: 체인 중립 검증 인터페이스와 실행 엔진
- `adapters/bitcoin-pow/`: Bitcoin 헤더와 작업증명 검증기
- `adapters/ethereum-sync-committee/`: Ethereum light-client 증거 검증기
- `adapters/solana-alpenglow/`: Solana 증거 검증기
- `test-vectors/`: 회귀 시험용 공개 데이터

## 개발 및 확인

저장소 루트에서 `./gradlew test`, Android 앱에서 `./gradlew testDebugUnitTest assembleDebug`를 실행합니다. Android 빌드 및 실제 휴대폰 설치·배터리 측정 상태는 각 실행 기록에 따로 표시합니다. 실기기 계측을 마치기 전에는 하루 배터리 1% 미만을 달성했다고 표시하지 않습니다.

개발은 `development/*` 브랜치와 Pull Request에서 진행합니다. 시험 실패나 미실시 항목은 숨기지 않습니다. 공개 라이선스와 의존성 고지 검토를 마치기 전에는 공개 Release를 만들지 않습니다. POND 설치·업데이트는 고정 웹 주소를 통해 제공하며, 정식 서명 APK와 공개 배포 설정은 아직 준비 중입니다. 상태는 [고정 업데이트 기준](docs/mobile1-release-baseline.md)을 확인합니다.
