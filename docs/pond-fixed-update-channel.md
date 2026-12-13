# POND 고정 다운로드·업데이트 주소

## 사용자 주소

- 고정 페이지: https://pond-mobile1-download.vercel.app/download
- 최신 APK: https://pond-mobile1-download.vercel.app/download/latest.apk
- 최신 버전 정보: https://pond-mobile1-download.vercel.app/download/latest.json
- 새 릴리스에서도 사용자 주소는 그대로 유지한다.

## 앱 업데이트 동작

POND 설정의 업데이트 버튼은 고정 HTTPS 페이지를 연다. 페이지는 latest.json에서 배포 상태, 버전, APK SHA-256을 읽는다. Android가 APK 서명 확인과 설치 확인을 처리한다. 업데이트하려면 applicationId와 release 서명 인증서가 계속 같아야 하고 versionCode는 증가해야 한다.

## Actions 비밀 설정 없이 배포

APK 서명과 공개 배포는 GitHub Actions에서 실행하지 않는다. GitHub의 CI·보안 점검은 그대로 두고, 배포 담당자가 검토된 main 소스에서 개인 PC로 서명 APK를 빌드한 뒤 Vercel CLI로 고정 주소에 올린다. GitHub Actions secret은 필요하지 않다.

최초 1회 PC에 Android SDK/빌드 도구와 Vercel CLI를 준비하고 `vercel login`으로 로그인한다. 로그인 토큰은 Vercel CLI의 로컬 계정 저장소에서 사용하며 소스나 저장소에 넣지 않는다. Vercel 계정은 POND 프로젝트에 배포 권한이 있어야 한다.

## 릴리스 순서

1. POND 저장소의 검토된 변경을 main에 반영하고, Android `versionCode`를 이전 배포보다 높인다.
2. 개인 보관 중인 영구 POND release keystore를 준비한다. 키 파일과 비밀번호를 저장소·ZIP·웹사이트·채팅에 올리지 않는다. 같은 키를 안전하게 백업하고 모든 업데이트에서 재사용한다.
3. 깨끗한 main 작업 폴더에서 `bash scripts/release-pond.sh`를 실행한다. 스크립트가 키 파일 경로와 alias, 비밀번호를 로컬 입력으로 받고 APK를 빌드한다.
4. 스크립트가 앱 ID, 버전 증가, APK 서명과 인증서 지문을 확인한다. 이미 APK가 배포된 뒤에는 다른 인증서의 업데이트를 거부한다.
5. 스크립트는 APK와 버전 정보, SHA-256을 임시 배포 폴더에 만들고 Vercel CLI의 계정 세션으로 기존 POND 프로젝트에 production 배포한다.
6. 고정 URL에서 매니페스트와 APK를 다시 내려받아 버전·서명·SHA-256을 확인한다.

서명 키가 아직 없거나 기존 설치 APK와 같은 키인지 확인할 수 없다면 새 키를 임의로 만들어 업데이트 APK를 배포하지 않는다. 첫 정식 릴리스 서명은 이후 업데이트의 기준이 되므로 오래 보관할 키를 확정한 뒤 진행한다.

## 현재 상태

POND 고정 다운로드 페이지는 공개 production에 배포되어 있다. 최신 매니페스트는 현재 `unavailable`이고 latest.apk는 아직 게시되지 않았다. 위 로컬 릴리스 절차는 구현 중이며 실제 APK 빌드·서명·휴대폰 업데이트가 성공하기 전에는 APK 배포 완료로 표시하지 않는다.
