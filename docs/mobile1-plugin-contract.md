# 모바일1 체인 플러그인 연동 계약 v1

## 목적과 범위

모바일1은 체인 중립 실행기와 체인별 검증 플러그인을 분리한다. 이 계약은 개인 개발자, 기업, 기관이 자기 체인을 연결할 때 필요한 검증 입력·출력과 안전 조건을 정의한다. 계약만 맞추면 아무 체인이나 자동 검증되는 것은 아니다. 각 체인의 합의·확정 규칙을 구현한 별도 플러그인과 검증 자료가 필요하다.

현재 공통 런타임 API는 `core/src/main/kotlin/core/MobileRuntime.kt`에 있다. 고정 요청형 플러그인 외에 앞선 응답에 따라 다음 API 호출이 달라지는 `EvidenceWorkflowPlugin`도 제공한다. 모바일 앱은 현재 이더리움 메인넷 라이트 클라이언트를 기본 등록하며, 가져온 이더리움 프로필만 그 경로에 전달할 수 있다. 다른 체인은 아직 등록하지 않았다.

## 반드시 구현할 체인 규칙

플러그인 제출자는 아래 값을 근거 자료와 함께 명시한다.

1. 체인 ID와 네트워크 ID 및 mainnet/testnet/private deployment 구분.
2. 최초 신뢰 앵커를 얻고 검증하는 방법. RPC가 반환한 체크포인트를 그 자체로 신뢰하지 않는다.
3. 확정성(finality) 정의와 검증에 필요한 증거. 단순히 API가 `finalized`라고 표시한 것은 암호학적 증거가 아니다.
4. 서명 알고리즘, 키 직렬화, 서명 도메인/version, fork 또는 epoch 전환 규칙.
5. 위원회/검증자 집합과 stake 또는 quorum 가중치 계산, 집합 교체 증명.
6. 체크포인트 위치 비교, 동일 높이 충돌, 롤백·replay·stale 증거 처리.
7. 출처에서 필요한 endpoint/메시지 형식, 출처 독립성 기준, 실패·불일치 처리.
8. 최대 증거 크기, 요청 수, 응답 시간, CPU/메모리 예상 상한.

규칙 하나라도 모르면 `VERIFIED`를 반환하지 않고 `UNVERIFIED` 또는 명시된 오류로 끝낸다.

## Kotlin 플러그인 계약

플러그인은 `core.ChainPlugin`을 구현한다. 여러 단계 증거 수집이 필요한 체인은 `core.EvidenceWorkflowPlugin`을 구현하고, 직접 네트워크 계층을 만들지 말고 `EvidenceExchange`를 통해서만 요청한다.

- `descriptor`: 정확한 `ChainRef`, 체인 높이 순서를 비교하는 `CheckpointComparator`, 요구하는 `SourcePolicy`를 제공한다.
- `requests(anchor, current, sources)`: 정해진 source ID와 route-relative operation만 요청한다. 임의 URL을 operation에 넣지 않는다. `RunBudget`의 상한 안에 요청을 계획한다.
- `assess(anchor, current, responses)`: 출처가 준 값이나 HTTP 200만으로 성공시키지 않는다. 모든 암호 증거, 신뢰 앵커, freshness, quorum, 네트워크 ID를 검증하고, 검증 후 후보 체크포인트와 증거 digest를 반환한다.
- 단계형 플러그인은 `assessWithTransport(...)` 안에서 요청을 단계별로 만든다. 공통 실행기가 매 요청·시도·응답 바이트·기한·취소를 집계하고 제한한다. 한 단계라도 실패하거나 한도를 넘으면 `VERIFIED` 기록/체크포인트 토큰을 발급하지 않는다.
- candidate checkpoint는 같은 체인·네트워크이고 current보다 앞으로만 이동할 수 있어야 한다.
- plugin은 APK 서명 키나 사용자 비밀키에 접근하지 않는다. 사용자 거래 서명/블록 제안/합의 투표 기능은 제공하지 않는다.

Transport는 `core.EvidenceTransport`로 주입한다. HTTPS, redirect 금지, 제한된 streaming read, timeout/cancellation, retry cap, 요청·응답·전체 실행 byte 예산은 transport가 지킨다. 모든 응답은 비신뢰 자료다.

## 필수 시험 벡터와 공격 시험

각 plugin에는 재생 가능한 실제 공개 벡터와 정해진 expected result를 제출한다. 실제 공개 데이터는 출처·수집 시각·정규화 여부를 기록한다. 재현용 synthetic fixture는 실제 수집본과 구분한다.

필수 시험은 최소한 다음을 포함한다.

- 정상 bootstrap, 정상 finalized 증거, 정상 state/committee update.
- 서명·Merkle/state proof·validator/committee list·domain/version의 각 변조.
- quorum 미달, 잘못된 네트워크/chain ID, fork/epoch 경계 오류.
- 출처 불일치, 출처 하나 이상 실패, 같은 운영자의 다중 endpoint, malformed/oversized 응답.
- stale/replay 증거, 기존 checkpoint보다 이전 후보, 같은 위치의 다른 block ID.
- HTTP 429/503 retry 제한, timeout, cancel, cap+1 byte.

변조 시험은 예외가 어디서 나든 최종적으로 성공 기록과 체크포인트 갱신이 없음을 확인한다. 시험을 통과시키려고 expected result를 느슨하게 만들지 않는다.

## 배포 및 조직별 연동

- v1은 검토된 앱 내장 플러그인만 실행한다. 검토되지 않은 동적 코드 다운로드는 하지 않는다.
- 조직용 private network는 사용자 또는 조직이 제공한 주소로 접근할 수 있어야 하지만, 주소가 증명 신뢰를 대신하지 않는다. 플러그인은 네트워크 자료의 암호 증거를 독립 검증한다.
- 지원 배포를 위해 앱 빌드에 plugin ID/version/hash와 지원 네트워크, trust profile 형식, resource cap을 명시한다. 서명된 앱/플러그인 allowlist와 업데이트 검증을 추가한다.
- 각 조직은 trust anchor 배포·교체/폐기 책임, RPC 운영자 식별 방법, 개인정보/보존 정책, 최신성 요구를 문서화한다.
- 공개 지원 전 공통 conformance 시험, 독립 코드 검토, 실제 기기 자원 시험을 완료한다. 기관 명칭이나 운영자 수만으로 보안 승인을 표시하지 않는다.

## 이더리움 연결 상태

- `EthereumMobilePlugin`은 모바일 실행기에서 `EthereumLiveLightClient`로 요청을 단계적으로 전달하고, HTTPS 수송은 공통 요청·바이트 예산을 기록한다. 기존 BLS·Merkle·fork domain·finality·두 출처 root 검증이 성공해야 체크포인트 후보가 나온다.
- 이더리움 anchor `TrustAnchor.payload`는 big-endian 8바이트 unsigned period다. `anchorCheckpoint.position`과 `current.position`은 신뢰한 Beacon slot의 십진 문자열이고, `blockId`는 32바이트 finalized root(0x 접두사 허용)다. 체크포인트의 현재 slot/root도 독립 근거로 사용자 확인이 필요하다.
- 출처 `routeKind`는 `beacon-api`, `route`는 경로 접두사가 없는 HTTPS Beacon API base URL이어야 한다. source ID는 서로 달라야 하고 Beacon client가 호스트와 operator ID의 중복을 거부한다. 공통 source policy도 두 개의 `CONFIGURED_REGISTRY` 운영자·네트워크 그룹을 요구한다. 주소와 operator ID 문자열은 실제 운영 주체가 다르다는 암호학적 증명이 아니다. 가져온 프로필은 `USER_DECLARED`로 낮춰지므로, 신뢰된 구성 registry가 앱에 추가되지 않은 현재는 가져온 이더리움 프로필이 실행 불가 상태다.
- 앱에는 Ethereum plugin과 bounded HTTP 전송이 등록됐지만, Android 전체 빌드·실기기 실행·공개 Beacon API 통합은 아직 확인되지 않았다. 저장 bootstrap 벡터도 없어서 full bootstrap-to-finality 통합 시험은 미완료다. 따라서 이더리움이 이 빌드에서 실제 작동한다고 주장하지 않는다.
- 비트코인/솔라나 plugin의 새 모바일 runtime 등록은 아직 없다. 체인별 등록과 실제 데이터 통합 확인 전까지 지원한다고 표시하지 않는다.

## 신뢰 프로필 파일 가져오기

Android 앱은 `application/json` 파일을 가져와 체인·네트워크·anchor ID·현재 체크포인트·증거 출처·실행 예산을 보여 준 뒤 저장을 확인받는다. 파일 크기는 2 MiB 이하이며, 가져온 파일 자체는 어떤 필드도 자동 신뢰하지 않는다. 앱이 가져오기 화면에서 `trustConfirmed=false`로 강제하고, 출처의 `assurance`도 `USER_DECLARED`로 낮춘다. 사용자가 화면에서 신뢰 시작점을 확인하고 동의한 경우에만 저장한다. 운영자 독립성을 정책으로 요구하는 체인은 서명/핀된 앱 제공 레지스트리나 추가 관리 경로가 없으면 시작할 수 없다.

파일은 `NodeProfileStore`가 저장하는 프로필 객체 필드 형식을 사용한다: `profileId`, `chainId`, `networkId`, `anchorId`, Base64 `anchorPayload`, `anchorCheckpoint`, `current`, `sources`, `budget`, `trustConfirmed`. 체크포인트 객체에는 `chainId`, `networkId`, `position`, `blockId`, Base64 `proofContext`가 들어간다. 출처 객체에는 `sourceId`, `operatorId`, `networkGroup`, `assurance`, `route`, `routeKind`가 있고, 예산 객체에는 최대 요청·시도·응답·전체 송수신 바이트·deadline이 들어간다.

JSON 파일은 구성 값만 전달한다. 개인키·토큰·인증정보를 넣으면 안 된다. `anchorPayload`와 체크포인트는 체인의 공개 검증 규격에 맞는 실제 자료여야 한다. 프로필을 가져온 것만으로 체인이 지원 상태가 되지 않는다. 해당 chain ID의 검토된 plugin과 전송 계층이 앱에 등록되고, 실제 벡터·conformance 시험이 통과해야 실행 버튼이 활성화된다.
