# 모바일1-3 새워커1 — Bitcoin 실행 경로·해시 재사용 검토

## 범위와 변경

`모바일1-2/`를 읽기 전용 기준으로 복사한 `모바일1-3/`만 작업했다. 변경은 다음 세 파일과 이 보고서에 한정한다.

- `adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinHeader.kt`
- `adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinLiveAdapter.kt`
- `adapters/bitcoin-pow/src/test/kotlin/bitcoin/BitcoinPowTest.kt`

`core/Protocol.kt`, `core/MobileRuntime.kt`는 전체 연결·바이트 복사 경계를 검토했으나 수정하지 않았다. Android, 다른 어댑터, HTTP 구현은 수정하지 않았다.

## 실제 해시 경로와 횟수

Android의 `BitcoinAdapterBridge`는 `VerificationEngine.verify(adapter, trust)`를 호출한다. 공통 `VerificationEngine`은 `latestFinalized()` 후 `fetchEvidence()`를 부르고, 이어 `BitcoinWorkHeadersEvidenceVerifier.assess()`를 실행한다. 어댑터의 `fetchEvidence()`는 응답 헤더를 `BitcoinHeader.fromHex()`로 파싱하고, anchor를 공개 `checkProofOfWork()`로 확인하고, `BitcoinPowVerifier.verify()`로 claimed chain work를 계산한 후 raw header 복사본을 evidence에 넣는다. evidence verifier는 신뢰 체크포인트·confirmation·헤더 수를 검사하고 같은 헤더를 다시 `verify()`한다. 즉 evidence verifier의 재검증은 신뢰 경계에서 필요하지만, 어댑터 사전 검증도 별도로 수행되어 전체 live 경로에는 반복 계산이 남아 있다.

2,023개 실제 mainnet 벡터(836640–838662, retarget 838656)에서 `BitcoinPowVerifier.verify()` 한 번의 정확한 수는 시험용 `MessageDigest` provider로 확인했다.

| 경로 | SHA-256d 횟수 | JCA SHA-256 `digest()` 호출 수 | 산출 근거 |
|---|---:|---:|---|
| 이전 전체 재해시 방식 | 4,048 | 8,096 | 2,023 parse + 2,023 PoW 재해시 + retarget context parse/PoW 2회 |
| 현재 `verify()` | 2,023 | 4,046 | 헤더별 `fromBytes()` 한 번, PoW 비교는 같은 호출 안의 파싱 결과 hash 사용 |

요청의 “2,048→2,023”은 이 소스나 보존 벡터에서 재현되지 않았다. 코드/기존 감사 증거가 뒷받침하는 정확한 수는 **4,048→2,023 per verifier call**이다. 이 수치는 verifier 1회의 측정값이다. 한 번의 전체 실시간 실행은 응답 헤더 파싱, adapter preflight verifier, evidence verifier를 모두 지나므로 2,023회로 끝난다고 표현할 수 없다. 또한 현재 adapter 설정은 checkpoint 뒤 최대 2,016개 헤더만 한 번에 요청하므로 2,023개 보존 벡터 전체는 직접 verifier/evidence-verifier 시험으로 검증했으며 한 번의 live adapter fetch로 재현하지 않았다.

전체 live 호출에 대한 소스 경로 산출 예: checkpoint가 836640인 최대 구간은 anchor 포함 N=2,017개 헤더다. adapter가 원격 응답을 파싱할 때 N회, anchor의 별도 PoW 확인에 1회, retarget context(836640)를 따로 가져와 파싱하며 1회, adapter preflight `verify()`에 N회, core가 부른 evidence verifier `verify()`에 N회가 있어 **6,053 SHA-256d**다. 두 verifier에서는 retarget context가 이미 파싱/검증된 같은 높이의 anchor raw와 일치하므로 중복 parse/PoW는 생략된다. 이는 코드를 따라 계산한 상한 구간의 호출 수이며 현장 네트워크 계측 결과는 아니다. evidence 검증은 신뢰 경계의 필수 검증이고, adapter preflight도 유지했으므로 이 반복을 이번 변경으로 제거했다고 주장하지 않는다.

`BitcoinHeader.fromBytes()`가 입력 `ByteArray`를 복사한 뒤 계산한 `hash`를 verifier 호출 안에서만 사용한다. 중간 객체는 외부에 노출되지 않는다. retarget context도 정확한 높이의 로컬 파싱 객체 raw와 `contentEquals`일 때만 재사용한다. 범위 밖 context는 다시 파싱하고 PoW를 검증한다. public `checkProofOfWork(header)`는 계속 현재 mutable `header.raw`를 재해시한다. 따라서 호출자가 공개 `raw`를 바꾼 뒤 오래된 `hash` 값을 신뢰하는 동작은 없다.

## 중복 복사 비용

- verifier에서 기존 `parsedByHeight` map을 만들던 2,023개 Pair/HashMap entry는 offset 계산과 리스트 인덱싱으로 바꾸었다. 해시·검증 결과에는 영향이 없다.
- evidence digest의 기존 `headers.fold(ByteArray(0)) { acc, bytes -> acc + bytes }`는 2,023개 × 80-byte 벡터에서 누적 output 배열 총 **163,782,080 bytes**를 복사·할당한다(Σ 80i, i=1..2023). 이후 prefix와 결합하는 배열도 추가로 만든다. 이를 prefix 1개와 header별 `MessageDigest.update()`로 바꿨다. 기존 canonical digest bytes와 일치하는지 전체 벡터 시험에서 비교했다. 이 값은 소스 구조에서 계산한 누적 할당량이며 런타임 heap 측정치는 아니다.
- 남긴 복사는 외부 입력 배열→`BitcoinHeader.raw` snapshot, adapter evidence 생성 시 raw 복사다. 둘은 공개 mutable `ByteArray`와 외부 evidence 경계를 보호한다. core의 `ChainCheckpoint.proofContext`, `TrustAnchor.payload`, `EvidenceRequest.payload`, `EvidenceResponse.body`도 생성 시/반환 시 방어 복사를 하므로 보안 경계로 유지했다. `FinalityEvidence.WorkHeaders` 자체는 mutable byte array 목록을 보유하므로, 공유 참조가 있는 외부 producer가 동시 변조할 가능성은 별도 프로토콜/API 설계 위험으로 남는다. 현재 adapter는 evidence에 별도 raw 복사본을 준다.

## 시험과 실행 기록

추가/확인한 JVM 시험은 보존 실데이터의 이전 full-rehash 결과와 최적화 결과의 chain work/final hash 동등성, 런타임 해시 호출 카운트, evidence verifier 전체 벡터 재검증과 canonical digest 동등성, retarget context 필요 조건, retarget 직전 체크포인트에서 새 invocation으로 재시작, checkpoint/prev-link/reorg-splice/difficulty/PoW 변조 거부, caller raw 변이 후 public PoW 재해시, 입력 배열 snapshot이다. fresh invocation 시험은 verifier 재시작 경로만 모사하며 Android 앱 저장소 복구나 실제 기기 재부팅 시험은 아니다.

직접 Kotlin compile 명령:

```sh
WS="$PWD"
ROOT="$WS/mobile1-3-work/모바일1-3"
M2="$WS/work/local-m2"
COMPILER_CP=$(find "$M2" -name '*.jar' -print | paste -sd:)
OUT="$ROOT/adapters/bitcoin-pow/build/manual-test"
mkdir -p "$OUT"
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 1.8 -classpath "$COMPILER_CP" -d "$OUT" \
  "$ROOT/core/src/main/kotlin/core/Protocol.kt" \
  "$ROOT/core/src/main/kotlin/core/MobileRuntime.kt" \
  "$ROOT/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinHeader.kt" \
  "$ROOT/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinLiveAdapter.kt" \
  "$ROOT/adapters/bitcoin-pow/src/main/kotlin/bitcoin/LiveCheck.kt" \
  "$ROOT/adapters/bitcoin-pow/src/test/kotlin/bitcoin/BitcoinPowTest.kt" \
  "$ROOT/adapters/bitcoin-pow/src/test/kotlin/bitcoin/BitcoinLiveAdapterTest.kt"
```

Then compiled and ran a temporary JUnit-method reflection runner:

```sh
CP="$OUT:$COMPILER_CP"
"$WS/work/toolchains/jdk17/bin/javac" -cp "$CP" /tmp/RunBitcoinTests.java
(cd "$ROOT" && java -cp "/tmp:$CP" RunBitcoinTests)
```

Observed: **25 passed, 0 failed** (BitcoinPoW tests and existing BitcoinLiveAdapter tests). Kotlin compilation succeeded with warnings from the untouched private data-class constructor visibility and existing deprecated `URL(String)` use. Official Gradle command `./gradlew :adapters:bitcoin-pow:test` was attempted; wrapper could not download Gradle 8.10.2 and failed with `java.net.SocketException: Network is unreachable`. Temporary `build/manual-test` classes were removed after the run.

No new wall-time, heap, or Android energy benchmark was run. The prior host-JVM experiment is not a production or phone measurement; timing/heap results do not prove battery savings. No physical-device reboot/Doze/thermal test was possible. Reorg coverage is a link splice and difficulty mutation rejection, not competing-chain fork-choice or persisted checkpoint reorg recovery. Those limits remain unverified.
