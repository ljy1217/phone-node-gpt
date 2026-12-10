# Ethereum light-client 어댑터

이 어댑터는 사용자가 입력한 finalized block root와 sync committee period를 bootstrap 신뢰 시작점으로 받습니다. 설정된 두 Beacon API 출처에서 표준 `bootstrap/{block_root}`, `updates?start_period=&count=`, `finality_update`를 읽고, SSZ/Merkle 경로와 BLS 서명을 확인합니다. 새 committee는 attested state에 대한 next committee branch 및 현재 committee 서명이 확인된 경우에만 사용합니다. 동일한 확정 root를 두 출처에서 확인하고, 새 체크포인트 후보를 앱에 반환합니다.

전송은 주입 가능한 인터페이스와 `HttpURLConnection` 기본 구현을 사용합니다. HTTPS만 허용하고 redirect를 따르지 않으며, 응답 크기/전체 수신량을 제한합니다. 429/503은 1·2·4초 지연 후 최대 세 번 재시도합니다.

현재 mainnet fork schedule은 Fulu까지 설정되어 있습니다. 더 뒤의 fork/schema는 알려진 형식으로 간주하지 않고 거부해야 합니다. 서명 슬롯의 현재 시각 대비 허용 나이는 기본 최대 8,192 slot입니다. 이 한도는 기기 시계 정확성을 증명하지 않습니다.

실제 mainnet update JSON 3건은 저장 벡터로 남아 있고, period 1929→1930→1931→1932의 committee 관계를 확인하는 시험이 추가되었습니다. 실제 bootstrap 응답과 bootstrap에서 시작하는 전체 실시간 전환 시험은 공개 API 연결이 막혀 확보하지 못했습니다. 이를 완료한 것으로 간주하면 안 됩니다.
