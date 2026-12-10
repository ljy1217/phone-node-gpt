# 모바일1-3 새워커6 — 독립 전수검사 결과

점검 기준: `모바일1-2` 압축 해제판과 `모바일1-3` 작업판의 파일·시험 결과 직접 대조. 이 문서는 새워커6의 독립 재시험 결과를 감독관이 취합했다. Android 계열 시험은 실행 환경 장애로 재실행하지 못했다.

## 독립 재실행 결과

| 범위 | 결과 | 판정 한계 |
|---|---:|---|
| 기준판 비 Android Kotlin/JVM suite | 109/109 통과 | Gradle task 실행이 아니라 직접 컴파일/JUnit 실행 |
| 모바일1-3 비 Android Kotlin/JVM suite | 117/117 통과 | Android 소스·Robolectric 시험 제외 |
| Bitcoin Pow 직접 시험 | 25/25 통과 | 실제 휴대폰 profile 경로·전력 성능을 확인한 것은 아님 |
| Solana Alpenglow adapter fixture 시험 | 15/15 통과 | 공개 mainnet 증거 검증은 미실시 |
| Android/Robolectric 및 APK | 미실시 | Gradle 8.13 다운로드 `Network is unreachable`; Android SDK/`android.jar`/adb 없음 |

## 범위 및 코드 대조

- 모바일1-2와 비교해 변경된 운영 Kotlin 소스는 Bitcoin header/verifier, Solana Alpenglow adapter, Key Attestation parser, Android controller/worker/status activity와 이전 WorkManager 작업 취소 migration이다. 새 시험, 감사 보고서, raw API 시도 기록이 추가됐다.
- `core/`, 루트/Android Gradle 설정, 다른 체인 adapter는 모바일1-3에서 변경되지 않았다. 최종 ZIP에는 모바일1-2 ZIP 자체가 중첩되지 않았다.
- 운영 체인 경로는 아직 단일 완성 구조가 아니다. Runtime registry에는 Ethereum plugin만 있고, Bitcoin profile plugin 및 Solana Alpenglow plugin은 등록되지 않았다. 따라서 앱에서 Bitcoin/Solana의 실제 독립 검증 시작을 확인하지 못했다.
- 실험 폴더의 97개 파일은 기존 기준판의 추적·비교 자료와 시험 근거가 섞여 있다. 이번 변경에서 새로 중복 운영 경로를 추가한 근거는 찾지 못했으며, 파일별 의존/보존 필요를 입증하지 않고 일괄 삭제하지 않았다. 실패한 실험이 운영 runtime에 연결된 증거도 확인하지 못했다.
- 측정 기록의 다중 행 charge-counter 합계/관측 횟수 단언이 모바일1-3 Android test에서 빠져 있는 것을 확인했다. 감독관은 이를 `MeasurementJournalTest.kt`로 보강했다: 계수기 측정이 있는 기록 2건과 legacy null 기록 1건을 두고 aggregate delta 합계와 기록 수가 행별 합계와 같은지 단언한다. 이 테스트 코드는 직접 확인했으나 Android/Robolectric 시험은 환경 장애로 실행하지 못했다.
- AndroidModuleTest에서 제거된 기존 개별 시험은 일부가 `RunPolicyTest`, `MeasurementJournalTest`, `StatusActivitySchedulingTest`, `LegacyNodeWorkMigrationTest`로 이동한 것을 확인했다. 다만 이 시험 파일들도 Gradle로 실행되지 않았다.

## 독립 보안·성능 판단

- Bitcoin header 시험에서 기존/신규 verifier 결과는 보존 벡터에서 같았고, 검증기 1회 SHA256d 호출 수는 4,048에서 2,023으로 줄었다. 이 측정 범위는 verifier 한 번이며, 전체 adapter/app 실행비용 감소나 배터리 절감으로 일반화할 수 없다.
- Solana adapter는 양 출처의 tip/evidence 불일치를 거부하는 fixture 시험을 통과했다. 신뢰 가능한 최초 위원회 provenance, 공개 운영자 독립성, 앱 runtime 등록은 미완료다.
- Ethereum live finality, Bitcoin의 앱 내 live profile, Solana의 실시간 mainnet 독립 검증은 이번 판에서 입증되지 않았다.
- Key Attestation ASN.1 파서와 Android UI/WorkManager 변경은 Android에서 컴파일 및 실행 확인을 하지 못했다. API 26 호환, 실제 StrongBox/TEE, 기기 설치 여부도 미검증이다.
- 새워커4의 측정 정책과 앱 귀속 배터리 계산을 실제 기기에서 검증하지 못했다. 24시간·72시간·7일 안정성, 발열, 추가 배터리 1%/0.5% 기준은 모두 미실시다.

## 최종 감사 판정

**부분 통과 / 제품 승인 보류.** 비 Android JVM 범위의 재현 가능한 시험과 일부 개선은 통과했다. Android 빌드·APK·설치·앱 경로 통합, 공개 체인의 폰 독립 검증, 실기기 전력 시험을 통과한 근거가 없다. 이 판을 제품 완성 또는 공개 승인으로 표시하면 안 된다.
