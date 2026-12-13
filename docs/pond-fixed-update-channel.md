# POND 고정 다운로드·업데이트 주소

## 사용자 주소

- 고정 페이지: https://pond-mobile1-download.vercel.app/download
- 최신 APK 경로: https://pond-mobile1-download.vercel.app/download/latest.apk
- 최신 버전 정보: https://pond-mobile1-download.vercel.app/download/latest.json

사용자에게 Actions 임시 산출물 주소를 배포 링크로 안내하지 않는다. 새 릴리스는 동일한 POND 전용 주소 아래의 APK와 버전 정보만 갱신한다.

## 앱 업데이트 동작

POND 설정의 업데이트 버튼은 위 고정 HTTPS 페이지를 연다. 페이지는 latest.json을 캐시 없이 읽어 배포 상태·버전·APK SHA-256을 표시한다. 설치 확인과 앱 서명 검사는 Android가 처리한다. 기존 설치본을 덮어쓰려면 앱 ID와 release 서명이 계속 같고 versionCode가 증가해야 한다.

## 릴리스 자동화

.github/workflows/pond-web-release.yml은 pond-v* 태그 또는 수동 실행에서 APK를 빌드하고 서명·ZIP·SHA-256을 검사한 뒤 같은 Vercel production 프로젝트로 latest.apk와 latest.json을 배포한다.

필요한 GitHub Actions secrets:

- POND_RELEASE_KEYSTORE_BASE64
- POND_RELEASE_STORE_PASSWORD
- POND_RELEASE_KEY_ALIAS
- POND_RELEASE_KEY_PASSWORD
- VERCEL_TOKEN
- VERCEL_ORG_ID
- VERCEL_PROJECT_ID

서명 키를 소스, APK 배포 ZIP, 웹사이트, 공개 Actions 로그에 넣지 않는다. 모든 후속 APK에서 같은 release key를 사용하고 안전하게 백업한다. 위 secrets가 설정되기 전에는 정식 APK를 만들 수 없다.

## 현재 배포 상태

POND Vercel project는 생성됐으나 비공개 보호가 켜져 있어 공개 production 페이지는 아직 배포하지 않았다. 공개 배포를 위해 SSO 보호를 해제하는 설정 변경이 자동 검토에서 거절됐다. 이 보호를 우회하지 않는다. 공개 접근 가능한 사용자 도메인 또는 해당 설정의 승인 전에는 주소를 공개 다운로드 링크로 안내하지 않는다.

latest.json은 초기 상태에서 unavailable이다. 정식 서명 키, 배포 비밀값, 공개 주소 접근이 확인되고 APK 업데이트를 시험하기 전에는 공개 배포 완료로 표시하지 않는다.
