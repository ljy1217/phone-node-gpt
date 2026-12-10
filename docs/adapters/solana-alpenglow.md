# 솔라나 Alpenglow 어댑터

## 목적과 현재 범위

`adapters/solana-alpenglow`는 core 계약을 구현하는 별도 어댑터다. core와 다른 어댑터는 변경하지 않았다. 현재 실제 공개 벡터로 구현한 검증 경로는 **fast-finalization의 notarize 집계 서명**이다. 두 출처의 에포크 rank map이 정확히 일치하는지 확인한 뒤, bitmap 순위와 BLS 공개키를 연결하고 80% 이상 stake가 서명했는지 정수 산술로 검사한다.

인증서 feed 형식은 `CertificateProvider`로 분리했다. `PipeCertificateProvider`가 현재 형식 구현이다. 향후 공식 `getAgBlockFooterCert`가 배포되면 동일 인터페이스를 구현하는 provider를 추가하도록 했다. 이번 결과물에는 공식 RPC provider를 구현하지 않았다.

## 연결 설정

```kotlin
val adapter = SolanaAlpenglowAdapter(
    SolanaAlpenglowConfig(
        certificateSources = listOf("https://pipe.network/solana-data/alpenglow"),
        rankMapSources = listOf(
            "https://pipe.network/solana-data/alpenglow",
            "https://api.mainnet-beta.solana.com"
        ),
        expectedCluster = "mainnet-beta"
    )
)
```

`certificateSources`는 HTTPS feed 목록이며, tip 응답이 성공한 첫 주소를 사용한다. 선택한 주소에서 인증서 본문 요청이 실패하면 그 실행은 실패 처리한다. 각 주소에는 지원하는 `CertificateProvider`가 있어야 한다. 순위표는 서로 다른 두 호스트에서 반드시 받고, 에포크, 총지분, 순위, vote 계정, node 계정, BLS 키, 지분을 모두 대조한다. 불일치하면 증거를 내지 않는다. 공식 JSON-RPC rank map은 POST를 사용하므로 실제 통신 객체는 GET과 JSON POST를 모두 지원하는 `RpcJsonTransport`여야 한다. 기본 `UrlGetTransport`가 이 인터페이스를 구현한다. `RpcResponse`는 다른 Solana adapter와 같은 `status: Int, body: ByteArray` 모양이다.

클러스터 식별은 `expectedCluster` 설정과 rank-map 출처 주소의 클러스터 표식으로 한다. 예를 들어 `mainnet-beta` 설정에는 URL에 `mainnet-beta`가 포함된 rank-map 출처를 지정해야 한다. Pipe/RPC 응답에 `cluster`가 없으면 오류로 처리하지 않고, 해당 필드가 응답에 실제로 있을 때만 설정값과 대조한다. 어댑터는 응답에 없던 `cluster` 값을 만들어 넣지 않는다.

호출 순서는 `refreshTrust(current)`로 에포크 rank map을 갱신하고, core `VerificationEngine`에 반환된 `TrustSnapshot`을 전달하는 방식이다. core는 `currentEpoch()`가 받은 신뢰 스냅샷의 에포크와 다른 경우 검증을 먼저 보류한다.

## 통신 제한

- `HttpURLConnection`만 사용하며 HTTPS만 허용한다. 리다이렉트는 따라가지 않는다.
- 본문은 한도 내에서 직접 읽는다. `InputStream.readNBytes`와 `java.net.http`는 사용하지 않는다.
- 응답별 기본 최대 크기는 512,000바이트, 실행별 기본 데이터 한도는 2,000,000바이트다. 설정으로 더 낮추거나 높일 수 있다.
- 타임아웃 기본값은 10초다. HTTP 429·503 응답에 대해 1초, 2초, 4초 대기 후 재시도하며, 최초 요청까지 최대 4회 시도한다.
- 재시도는 HTTP 응답 429·503에만 적용한다. 연결 예외·시간 초과는 자동 재시도하지 않는다.

## 서명과 bitmap

fast-finalization의 현재 구현은 `notarize` 투표 메시지 43바이트를 확인한다. 형식은 `tag=1 (u8) || slot (u64 little-endian) || block_id (32 bytes) || shred_version (u16 little-endian)`이다. 이 형식과 인증서 종류별 검증 근거는 Agave `votor-messages/src/wire.rs`의 `VotePayloadToSign` 및 `bls-cert-verify/src/cert_verify.rs`에 있다.

bitmap v0은 `version (u8=0) || rank_count (u16 little-endian) || rank bitset`이다. 순위 수가 rank map의 멤버 수와 같아야 하며, 길이와 마지막 바이트의 미사용 비트도 검사한다. 각 set bit의 공개키를 모아 BLS fast aggregate verify를 실행한다. 지분 비율은 부동소수점 없이 `서명 지분 × 5 >= 전체 지분 × 4`로 판정한다.

같은 rank bit는 bitmap 구조상 한 번만 처리한다. rank map에 동일 BLS 키가 여러 rank로 나오면 서명 검증 입력은 bitmap에 선택된 키를 유지하지만, 지분 계산은 그 BLS 키의 첫 rank만 더한다. 순위표 자체의 중복 rank, 비연속 rank, 잘못된 키 길이, 지분 합계와 totalStake 불일치는 거부한다.

## BLS 라이브러리

BLS12-381은 기존 이더리움 sync-committee 모듈과 같은 `org.bouncycastle:bcprov-jdk18on:1.85`를 사용한다. 이유는 이미 잠금판 안에서 동일한 Bouncy Castle BLS API를 사용하고 있어 의존성 종류를 늘리지 않고, 이 라이브러리의 JVM 코드 경로를 재사용할 수 있기 때문이다. JNI 네이티브 라이브러리는 사용하지 않는다. BLS 서명은 압축 G2 96바이트, 공개키는 압축 G1 48바이트이며 BLS proof-of-possession API의 `fastAggregateVerify`를 호출한다. 기본 DST는 해당 라이브러리 API 경로를 따른다. BC API 설명은 집계 전 공개키별 proof-of-possession가 확인됐다는 전제를 둔다. 이번 rank-map 응답에는 별도 PoP proof가 없어, 등록 시 체인 검증이 시행된다는 프로토콜 전제와 다중 출처 대조에 의존한다. 순위표 응답만으로 그 등록 과정을 다시 증명하지는 않는다.

라이브러리 사용 가능성은 JVM 기준으로만 코드에 반영했다. Android minSdk 26 기기에서 Gradle Android 빌드, 패키징, 실행은 이 환경에서 확인하지 못했다. 따라서 Android 호환성은 **미확인**이다. 암호 라이브러리를 실제 앱에서 쓸 때는 minSdk 26 빌드와 저사양 기기 시험이 필요하다.

## 2라운드·기타 증명서

`finalization`, `slow-finalization`, `slow-finalisation` 종류에 `finalize` 집계가 있으면 tag 2의 11바이트 메시지(`tag=2 || slot (u64 LE) || shred_version (u16 LE)`)를 구성해 BLS 집계 서명을 확인하고 `서명 지분 × 5 >= 전체 지분 × 3`으로 60% 기준을 적용한다. 이 경로는 실제 2라운드 공개 인증서 벡터가 제공되지 않아 end-to-end 정답 시험을 하지 못했다.

`notarize-fallback`처럼 base-3 bitmap으로 한 aggregate signature 안에서 서로 다른 primary/fallback 메시지를 섞는 종류는 이번 구현에서 **UNVERIFIED**다. Bouncy Castle 1.85에는 PoP suite의 `aggregateVerify(pks, messages, aggregate)` API가 있으나, rank별 메시지 선택과 base-3 bitmap 해석을 실데이터로 교차 검증할 인증서 벡터가 없어 이번에 서둘러 연결하지 않았다. notar-reward, skip, 알 수 없는 종류도 미검증이다.

## 신뢰 경계

기록에는 `trust=multi-source-comparison-only` 라벨을 남긴다. 이 라벨은 core `AttestationRecord`에 별도 신뢰 수준 필드가 없어 `evidenceDigest`에 넣었다. 두 출처(rank map)의 값이 일치했다는 뜻이지, 두 응답이 같은 원천 데이터·운영자·클라우드 경로에서 독립됐다는 보증은 아니다. rank map 응답 자체에 온체인 상태 증명이나 상태 루트 검증을 적용하지 않는다. 따라서 “서버를 완전히 배제한 rank-map 진위 검증”은 아직 아니다.

## 시험 벡터와 시험 상태

`src/test/resources/vectors/`에 공개 Pipe mainnet 인증서(slot 478807913), 공식 JSON-RPC rank map(epoch 1108), 공개 Pipe voters rank map(epoch 1108)을 원형 데이터로 저장했다. JUnit 시험은 이 fixture를 연결해 코어 검증 성공과 슬롯·block ID·서명·bitmap 변조 거부, rank-map 불일치, bitmap 길이/순위 수, 중복, 시간 초과·과대 응답, 429·503 재시도 경로를 검사하도록 작성했다.

**실제 실행 결과는 미실시**다. 제공된 Gradle wrapper는 Gradle 8.10.2 배포본을 받으려 했으나 이 실행 환경의 외부 네트워크가 차단되어 실패했다. 따라서 새 시험과 잠금판 기존 시험의 통과를 주장하지 않는다.

## 합치기 요청

1. `settings.gradle.kts`에 `adapters:solana-alpenglow` 모듈을 include 해야 한다. 요청 범위에 따라 이번 결과물에서는 이 파일을 변경하지 않았다.
2. 앱/엔진 조립 코드에서 `SolanaAlpenglowEvidenceVerifier`를 `VerificationEngine`의 evidence verifier 목록에 등록해야 한다.
3. Android minSdk 26 Gradle 빌드와 기기에서 Bouncy Castle 압축 해제·집계 검증을 시험해야 한다.
4. 2라운드 60% 경로를 실제 slow-finalization 인증서 벡터로 시험한다. base-3 fallback은 rank별 메시지 매핑과 distinct-message aggregate 검증을 추가해야 한다.

## 출처

- 공개 저장소 기준 당시 커밋: https://github.com/ljy1217/phone-node-/commit/feb342bdd15bbb2119e72c875b9fff3032ff25a
- Agave vote payload 직렬화: https://github.com/anza-xyz/agave/blob/master/votor-messages/src/wire.rs
- Agave 인증서 서명·stake 검증: https://github.com/anza-xyz/agave/blob/master/bls-cert-verify/src/cert_verify.rs
- Agave BLS vote 서명 검증: https://github.com/anza-xyz/agave/blob/master/bls-sigverify/src/bls_vote_sigverify.rs
- rank map JSON-RPC: https://solana.com/docs/rpc/http/getvatactivesetrankmap
- BLS signer bitmap / footer 스키마: https://github.com/rpcpool/yellowstone-grpc/blob/master/yellowstone-grpc-proto/proto/geyser.proto
- Bouncy Castle 1.85 PoP suite API (`fastAggregateVerify`, `aggregateVerify`): https://downloads.bouncycastle.org/java/docs/bcprov-jdk18on-javadoc/org/bouncycastle/crypto/bls/BLS12_381ProofOfPossession.html
- BLS12-381 라이브러리 릴리스 안내: https://www.bouncycastle.org/resources/new-release-bouncy-castle-java-1-85/
- 공개 인증서 피드 설명: https://pipe.network/solana/services/alpenglow-certs
