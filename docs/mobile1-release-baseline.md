# POND 모바일1 고정 웹 업데이트 기준

## 사용자 배포 주소

- 고정 다운로드·업데이트 페이지: https://pond-mobile1-download.vercel.app/download
- 최신 APK: https://pond-mobile1-download.vercel.app/download/latest.apk
- 최신 버전 매니페스트: https://pond-mobile1-download.vercel.app/download/latest.json
- 사용자에게 Actions 임시 artifact 주소를 안내하지 않는다.
- 릴리스 때마다 같은 POND 전용 경로의 파일을 갱신하며, 사용자 주소는 바꾸지 않는다.

## 앱 식별자와 서명

- applicationId는 `org.publicphoneverifier.android`로 유지한다.
- versionCode는 릴리스마다 증가시킨다.
- 모든 웹 배포 APK는 POND 전용으로 보관한 같은 정식 release key로 서명한다.
- 앱 ID 또는 signing certificate가 설치본과 다르면 Android가 덮어쓰기를 거부할 수 있다. 디버그 APK와 정식 서명 APK 사이 최초 전환은 별도 설치 안내가 필요할 수 있다.
- 서명 키와 비밀번호는 저장소, 코드, 웹사이트, ZIP, Actions 로그에 기록하지 않는다.

## 업데이트 흐름

1. 설정 화면의 업데이트 버튼이 POND 고정 HTTPS 페이지를 연다.
2. 페이지가 캐시되지 않는 latest.json에서 배포 상태·버전·APK 경로·SHA-256을 읽는다.
3. APK를 내려받고 Android가 서명 확인과 설치 확인을 처리한다.
4. pond-v* 태그 또는 승인된 수동 실행으로 release APK를 검사한 뒤 같은 Vercel production 프로젝트에 배포한다.

## 현재 구현 상태

- 앱 설정 화면의 업데이트 버튼은 POND 고정 페이지를 연다.
- POND 전용 다운로드 페이지와 최신 APK 메타데이터 파일이 소스에 있다.
- 앱 버전은 0.3.1 / versionCode 3으로 준비됐다.
- 공개 APK는 아직 없다. 정식 release key와 배포 비밀값 및 공개 접근이 확인되기 전에는 배포 완료로 판정하지 않는다.
- 실제 휴대폰에서 업데이트 설치와 데이터 보존을 확인해야 한다.
