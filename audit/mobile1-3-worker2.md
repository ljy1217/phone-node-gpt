# 모바일1-3 새워커2 — 암호·키 보안 점검

점검 범위: Ethereum BLS/SSZ/SHA 비용, Android Ed25519 검증, Android Keystore 서명과 Key Attestation 처리. W3 live API/transport/adapter flow 파일은 수정하지 않았다.

## 변경

- `android/app/src/main/java/org/publicphoneverifier/android/KeyAttestationVerifier.kt`: Google KeyDescription은 고정된 8개 top-level 필드로 정의된다. 이전에는 필드가 8개보다 많아도 앞의 challenge/security level만 읽고 받아들였다. 이제 정확히 8개가 아니면 거부한다.
- `android/app/src/test/java/org/publicphoneverifier/android/AndroidModuleTest.kt`: KeyDescription 추가 필드 거부 시험을 추가했다. Ed25519는 공개키/서명 길이 오류, 알고리즘 불일치, 캡처된 실제 서명의 1비트 변조 거부를 확인하도록 보강했다. 기대값을 느슨하게 바꾸지 않았다.

## 검토 결과 및 한계

- **Ed25519**: 검증기는 알고리즘과 32-byte 공개키/64-byte 서명 길이를 먼저 확인하고 Bouncy Castle lightweight `Ed25519Signer`에서 실패 예외를 `false`로 처리한다. 기존 시험은 실제 캡처 트랜잭션의 검증 결과가 JVM verifier와 일치하는지 비교한다. 이번에 입력 크기·알고리즘 오류와 서명 비트 변조 거부를 추가했다. 새 시험은 Gradle 실행 불가로 실제 수행되지 않았다.
- **Android Key Attestation**: 서명기는 P-256 ECDSA 키를 AndroidKeyStore에서 만들고 32-byte 난수 challenge를 넣는다. StrongBox 생성 실패 때 TEE 경로로 fallback하며 API 31 이상에서 security level을 StrongBox/TEE로 구분한다. 그 이전은 secure hardware 여부만 보고 StrongBox와 TEE를 구분하지 않는다고 표기한다. Android 문서상 StrongBox 요청 API는 API 28부터 제공되며, 코드는 API 28 미만에서 그 호출을 생략한다.
- 오프라인 attestation verifier는 호출자가 공급한 신뢰 루트와 폐기 serial 목록을 사용한다. 정확한 루트 DER 일치, 체인 서명 연결, P-256 leaf, challenge 및 보안 수준을 확인한다. 이것만으로 Google 신뢰 루트 최신성, 폐기목록 최신성, 인증서 유효기간, 기기 무결성/부팅 상태를 검증한다고 주장하지 않는다. 앱의 `verifyPersisted`는 `UNTRUSTED_POLICY_ID`만 허용하고 보유 중인 로컬 키의 지문과 서명을 확인하는 범위다.
- **BLS/SSZ/SHA 비용**: Ethereum live light client는 최소 342개의 committee 서명을 요구한다. 참여한 각 BLS public key를 매 검증마다 decompress하고 subgroup 검사(곡선 차수 곱셈)를 한 뒤 aggregate pairing 검증을 한다. 2개 출처의 finality를 각각 검증하므로 보통 이 비용이 출처마다 반복된다. 위원회 SSZ root는 512개의 48-byte 키를 32-byte chunk root로 만들고 Merkleize하며, proof는 고정 깊이 sibling 해시를 수행한다. 입력 위원회 크기·응답량은 코드에서 제한되지만 기기 실측 시간/전력/메모리는 측정하지 못했다. 유효 public key 캐시나 병렬 검증은 추가하지 않았다.
- **Android API 26 / Bouncy Castle**: Android 앱은 `minSdk=26`, 의존성은 `bcprov-jdk18on:1.85`다. Bouncy Castle 공식 README에서 `jdk18on`은 JDK 1.8 이상 계열을 뜻하고 라이선스는 별도 고지가 없는 한 MIT X Consortium 기반이라고 설명한다. 이는 Android D8/R8 변환 및 API 26 런타임 호환을 보증하지 않는다. 이 작업 환경에서 Gradle wrapper를 가져오지 못해 Android assemble/device 확인이 없어 API 26 호환은 **미검증**이다. 앱의 BLS 실행 성능도 미측정이다.

## 실제 시험 시도

실행 명령(작업판 루트):

```text
./gradlew :android:app:testDebugUnitTest :adapters:ethereum-sync-committee:test
```

결과: **미실시**. wrapper가 Gradle 8.10.2 배포본을 받으려 했지만 네트워크 연결이 막혀 실행 전 중단됐다. 원문:

```text
Downloading https://services.gradle.org/distributions/gradle-8.10.2-bin.zip
Exception in thread "main" java.net.SocketException: Network is unreachable
```

따라서 컴파일, Android 시험, 이더리움 시험, APK 생성은 확인하지 못했다. 시험 수 및 통과 수를 보고하지 않는다.

## 외부 근거

- Android Key Attestation KeyDescription 8-field ASN.1 schema: https://source.android.com/docs/security/features/keystore/attestation
- Android `setIsStrongBoxBacked` API 28: https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder
- Bouncy Castle Java artifact suffix, usage and license: https://github.com/bcgit/bc-java/blob/main/README.md
- Bouncy Castle official Java downloads describe `jdk18on` as Java 8 and later: https://www.bouncycastle.org/download/bouncy-castle-java/

## 후속 사양 확인 — Gloas (공식 upstream, 2026-12-10)

- **판정: 현재 파서는 Gloas를 지원하지 않으며, 지금은 fail-closed한다.** 제품 코드의 `EthereumMainnetForks`에는 Fulu(epoch 411392)가 마지막 규칙이고 `verifyApiVersion`은 해당 슬롯 규칙의 API version과 정확히 일치해야 한다. 따라서 `version: gloas`는 거부된다. 혹시 Gloas payload를 `fulu`로 잘못 라벨링하더라도 `parseHeader`는 Capella 이후의 `execution` 객체와 `execution_branch`를 요구한다. Gloas schema의 `execution_block_hash`/변경 execution branch 형태는 여기서 거부된다.
- 공식 `consensus-specs` master Gloas light-client 문서는 Gloas의 state generalized indices를 `current_sync_committee=2945`, `next_sync_committee=2946`, `finalized_root=735`로 바꾸며, execution proof 대상도 payload gindex 25에서 `signed_execution_payload_bid.message.parent_block_hash` gindex 2856으로 바꾼다고 명시한다. 현재 Fulu/Electra 코드의 Gloas 이후 지원 상수/분기가 없으므로 이를 검증할 수 없다.
- 공식 `beacon-APIs` master light-client updates schema는 Gloas response namespace/type를 정의하고, 응답 version은 fork별 schema를 고르는 데 쓰인다. 공식 `consensus-specs` 저장소는 Gloas를 stable fork가 아니라 unstable specification으로 표시하고 fork epoch를 TBD로 둔다. 따라서 여기서는 **Gloas가 현재 Ethereum mainnet에 활성화됐다고 주장하지 않는다**.
- 이 작업판에는 Gloas fixture, Gloas config/constants, Gloas parser test, Gloas live data가 없다. 현 상태의 명시적 미지원은 잘못된 gindex로 VERIFIED를 내는 것보다 안전하지만, fork 추가 시 schedule/schema/gindex 업데이트와 real/mock negative tests를 추가해야 한다.
- 공식 근거: [Gloas consensus light-client spec](https://github.com/ethereum/consensus-specs/blob/master/specs/gloas/light-client/sync-protocol.md), [Beacon API light-client updates schema](https://github.com/ethereum/beacon-APIs/blob/master/apis/beacon/light_client/updates.yaml), [consensus-specs fork status](https://github.com/ethereum/consensus-specs).
