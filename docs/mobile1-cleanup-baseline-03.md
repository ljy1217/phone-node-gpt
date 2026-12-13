# 모바일1 전체 코드 구조 재확인 및 정리 기준 03

작성일: 2026-12-13 (KST)
대상 저장소: `ljy1217/phone-node-gpt`만
정리 작업 브랜치: `development/mobile1-pond-cleanup-01`
기준 브랜치/커밋: `development/mobile1-pond-final-01` / `5afdbfcb9e019be6f4aaa1d432bf29e57afcb439`

## 이번 기준을 다시 잡은 이유

앞서 준비된 `POND-Mobile1-clean.zip`과 포함 APK는 `0c4638b9a6e57f23cfdd93b698adc7751ed8c622` 기준이다. 이 커밋과 현재 POND 개발 브랜치는 공통 조상 `ea578ea7ee970a4fdb1ae41b1211d723a2059911` 이후 서로 갈라졌고, 최신 POND 브랜치에는 이후 화면·예약·프로필·시험 변경이 추가됐다. 따라서 이전 ZIP/APK를 현재 최신 개발판이라고 배포하지 않는다.

## 저장소 정리 판정

- 최신 기준 트리: 514개 경로(파일과 디렉터리 항목 포함).
- Git 트리에서 APK 파일 경로는 발견되지 않았다. APK는 소스 저장소 밖의 Actions/Library 생성물로 관리한다.
- Git 트리 경로에 Jaro 이름은 없다. 이는 경로 검사 결과이며, 파일 전체 내용의 문자열 검사를 뜻하지 않는다.
- 앱 빌드 포함 모듈은 공통 core, Bitcoin PoW, Ethereum light client, Solana Alpenglow, Android app 및 시험 코드다.
- `adapters/solana-compatible/`은 settings와 Android 앱 의존성에 포함되지 않았고, 앱 외부의 독립 CLI 호출처도 확인되지 않았다. 선택된 체인에서 플러그인이 없으면 거부하는 테스트만 남아 있어, 이번 정리 브랜치에서 해당 4개 파일을 제거했다.
- 앱 빌드·자동시험에서 참조되지 않는 `audit/` 21개, `evidence/` 25개, `experiments/` 91개와 과거 루트 보고서 13개를 정리 브랜치에서 제거했다. 총 154개 파일이다.
- 제거는 새 정리 브랜치에서만 했다. 원래 기준 브랜치와 기존 Git 커밋 이력은 그대로 보존했다. 앱 시험 코드와 필요한 BTC·ETH·Solana 시험 벡터는 남겼다.

## 실제 최신 커밋의 자동 확인

- JVM 시험: GitHub Actions 실행 `49061052598`에서 성공.
- Android 단위시험 및 debug APK 컴파일: 같은 실행에서 성공.
- 보안·장시간 회귀 워크플로: `49061052594`에서 성공.
- 별도 PR 실행 `49061057110`은 Maven Central의 HTTP 429로 Robolectric 의존성을 받지 못해 실패했다. 코드 시험 실패로 판정하지 않는다. 실패 Android job은 재실행을 요청했다.
- 기준 커밋 `2070f522d89b22f6a9a92b80dcb10471896cfaee`에서 JVM·Android 시험과 APK 빌드가 성공했다. APK 서명 검증은 debug signer의 APK Signature Scheme v2로 통과했고, ZIP/APK SHA-256 대조도 통과했다. 다음 정리 커밋은 실행자료 제거만 포함하며 그 커밋 자체를 다시 시험·빌드한다.
- 실제 휴대폰 설치·네트워크 증거 검증·배터리 24시간 측정은 아직 증거가 없다. 기기 시험 통과로 표시하지 않는다.

## 정리 원칙 및 다음 순서

1. 최신 POND 코드를 별도 정리 브랜치에서 관리한다. 기준 브랜치와 다른 저장소는 변경하지 않는다.
2. CI가 BTC·ETH·SOL 실행 경로 및 필요한 시험자료를 포함한 소스 ZIP과 APK를 같은 커밋에서 만들도록 한다.
3. APK와 통합 ZIP의 커밋 식별자, SHA-256, ZIP 무결성 및 APK 서명을 기록한다.
4. Android 실패 재실행과 새 브랜치의 JVM/Android/보안 워크플로 결과를 확인한다.
5. 미사용 후보는 설정·호출·시험 참조를 확인해 정리 브랜치에서 제거했다. 원래 기준 브랜치와 전체 Git 이력으로 복구할 수 있다.
6. 실제 휴대폰 시험과 배터리 목표는 기기 측정이 확보될 때까지 미완료로 둔다.
