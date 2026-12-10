# 체인부품2-4-4 개발 보고

- 기준: 공개 저장소 inbox 가지의 `체인부품2-4-3.zip`.
- Pipe/RPC 응답에서 실제로 제공되지 않는 `cluster` 필드를 필수값으로 요구하지 않도록 수정했습니다. 클러스터 판정은 설정의 `expectedCluster`와 출처 주소에 두고, 응답 필드는 선택값으로만 확인합니다.
- Pipe voters 데이터 요청을 GET으로, Solana RPC rank-map 요청을 POST로 구분했습니다. 이로써 실제 Pipe 응답 형식대로 파싱합니다.
- 인증서 색인과 증명서 간 출처 불일치는 core 검증 결과에서 검증 불가 상태로 반환하고, rank-map 출처 불일치는 기존처럼 예외로 거부합니다. 시험 기대값을 완화하거나 시험 벡터를 바꾸지 않았습니다.
- 검증: `./gradlew :adapters:solana-alpenglow:test` 성공. 전체 JVM `./gradlew test`도 49개 통과, 실패 0, 오류 0, 건너뜀 0.
