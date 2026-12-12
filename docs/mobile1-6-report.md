# 모바일1-6 개발 보고

## 기준판

- `모바일1-5.zip`
- SHA-256: `ba084c6434cf7def325da70b4bf57bd37c538b027eb7577ebba3ee2d7deb263c`
- 압축 무결성 확인: 정상

## 변경 내용

- 이더리움 설정 화면에서 finalized root, sync committee period, block slot을 입력하고 앱의 신뢰 확인을 거쳐 실행 프로필을 만들 수 있게 했다.
- 앱 registry는 PublicNode와 ChainSafe Lodestar의 고정 Beacon API 호스트만 각각 `publicnode`, `chainsafe` 서비스 운영자로 인식한다. 사용자가 임의로 쓴 운영자 이름은 등록 신뢰로 승격되지 않는다. 두 출처 모두 Ethereum Mainnet이어야 하므로 network group 기준은 1개이며, 서로 다른 두 운영자의 응답 조건은 유지한다. 조직/인프라의 실제 독립성은 암호학적으로 증명할 수 없으므로 registry 자체가 보증한다고 주장하지 않는다.
- 실행 프로필은 기존 WorkManager → `NodeWorker` → `MobileRuntimeBindings` → `MobileVerifier` → `EthereumMobilePlugin` 경로를 사용한다. 별도 Ethereum 직접 실행 엔진은 이 경로에서 사용하지 않는다.
- bootstrap 응답의 실제 slot이 사용자가 입력한 checkpoint slot과 다르면 거부하도록 했다.
- 공통 엔진이 VERIFIED checkpoint update를 발급한 경우에만 Ethereum trust bootstrap root와 period를 그 확정점으로 전진시켜 다음 실행의 catch-up 양을 제한한다. 체크포인트 period rollback은 거부한다.

출처 안내: https://ethereum.publicnode.com/ , https://lodestar-mainnet.chainsafe.io/

## 시험

- 새 자동 시험: Android 프로필 생성 및 공통 엔진 사전검사 연결, 미등록 Beacon 호스트 거부, 검증된 확정점의 trust bootstrap 전진을 확인한다.
- 기존 실제 메인넷 자료 시험은 보존했다. 세 기간(1929–1931) BLS 검증, 실제 공개 Beacon update로 period 1931→1932 위원회 전환, 서명 비트 변조 및 Merkle branch 변조 거부를 포함한다.
- GitHub Actions Android/JVM 시험과 APK 생성 결과: 실행 뒤 이 보고서와 제출 결과물에 실제 로그·수치를 기입한다.

## 아직 확인하지 못한 사항

- 공개 Beacon API 양쪽을 사용한 앱 실시간 실행은 이 단계의 자동 시험에서 수행하지 않았다.
- 실제 휴대폰 설치·백그라운드 운용·배터리·발열 시험은 미실시다.
- 생성된 debug APK는 개발 시험용이며 배포용 키로 서명된 릴리스 APK가 아니다.
