# Public Beacon API attempt

- Target: `https://ethereum-beacon-api.publicnode.com/eth/v1/beacon/light_client/finality_update`
- Command: `curl --max-time 5 -sS -o /tmp/mobile1-beacon-check -w 'http=%{http_code} bytes=%{size_download}\\n' 'https://ethereum-beacon-api.publicnode.com/eth/v1/beacon/light_client/finality_update'`
- Result: exit code `28`; `curl: (28) Connection timed out after 5002 milliseconds`; HTTP `000`; downloaded bytes `0`.
- Classification: live API fetch was attempted but unavailable from this execution environment. No live response, endpoint correctness, or live transport performance is claimed.
