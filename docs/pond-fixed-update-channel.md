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

POND Vercel project의 SSO 보호는 대표 승인에 따라 해제했고, 고정 페이지는 공개 production에 배포되어 HTTP 200을 확인했다.

latest.json은 현재 unavailable이며 latest.apk 경로는 아직 404다. 정식 POND release key와 배포 비밀값이 설정되고 실제 휴대폰에서 설치·업데이트를 확인하기 전에는 APK 배포 완료로 표시하지 않는다.
