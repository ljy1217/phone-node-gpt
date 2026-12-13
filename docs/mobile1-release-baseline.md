# POND 모바일1 고정 웹 업데이트 기준

## 사용자 배포 주소

- 고정 다운로드·업데이트 페이지: https://pond-mobile1-download.vercel.app/download
- 최신 APK: https://pond-mobile1-download.vercel.app/download/latest.apk
- 최신 버전 매니페스트: https://pond-mobile1-download.vercel.app/download/latest.json
- Actions 임시 산출물 URL은 사용자에게 배포 링크로 안내하지 않는다.

## 앱 식별자와 서명

- applicationId는 `org.publicphoneverifier.android`로 유지한다.
- versionCode는 배포마다 증가시킨다.
- 모든 업데이트 APK는 같은 영구 POND release key로 서명한다.
- 앱 ID 또는 signing certificate가 설치본과 다르면 Android가 덮어쓰기를 거부할 수 있다.
- 서명 키와 비밀번호는 저장소, 코드, 웹사이트, ZIP, 채팅에 기록하지 않는다.

## 업데이트 및 배포 흐름

1. 앱의 업데이트 버튼이 POND 고정 HTTPS 페이지를 연다.
2. 페이지가 latest.json에서 배포 상태·버전·APK SHA-256을 읽는다.
3. APK를 내려받으면 Android가 서명과 설치를 확인한다.
4. 배포 담당자는 검토된 main에서 로컬 빌드 스크립트를 실행한다.
5. 스크립트는 서명·버전·기존 인증서 지문을 확인한 뒤 Vercel CLI 계정 세션으로 동일한 POND production 프로젝트에 배포한다.
6. 배포 뒤 고정 주소에서 APK와 매니페스트를 다시 내려받아 해시를 확인한다.

APK 빌드·서명·업로드에 GitHub Actions secret은 사용하지 않는다. Actions CI와 보안 검사는 소스 점검 용도로 유지한다.

## 현재 구현 상태

- 앱 업데이트 버튼과 POND 고정 다운로드 페이지가 준비되어 있다.
- 앱 버전은 0.3.1 / versionCode 3으로 설정되어 있다.
- 로컬 릴리스 스크립트가 구현되어 있다. 실제 정식 APK를 빌드·게시하고 휴대폰에서 업데이트하기 전까지 배포 완료로 판정하지 않는다.
- 정식 릴리스 키의 기존 설치본 호환 여부와 실기기 업데이트는 미확인이다.
