# ADR 0109 — 운영 1주 기록에서 나온 수정: 병렬 읽기 대기, 콜백 재요청, MCP 클라이언트 이름, gateway 요청 제한

- 상태: 채택 (2026-12-10)
- 관련: 0061·0080(요청 횟수 제한), 0103(LMS 자료 읽기), 0104(사용량 메트릭), 0107(접속 기록)
- 범위: `LmsMaterialReadService`, `McpAuthStateStore`, MCP 로그인 콜백 3개, `AccessLog`·`AccessLogFilter`,
  `McpToolCallMetrics`, `RateLimitFilter`·`RateLimitProperties`

## 배경

2026-12-03~12-10 운영 컨테이너 로그와 `access_events`에서 다음을 확인했다.

1. 한 사용자의 Claude 클라이언트가 `read_lms_material`을 10개쯤 동시에 보냈고, 20회 중 10회가 즉시 `BUSY`였다.
   같은 사용자의 두 번째 읽기는 기다리지 않고 바로 거절됐다(사용자당 1개 규칙, ADR 0103).
2. 한 사용자의 브라우저가 LMS 로그인 콜백을 같은 1회용 `state`로 약 90 ms 간격으로 두 번 보냈다. 하나는 로그인에
   성공했고, 다른 하나는 "인증 요청이 만료되었거나 유효하지 않습니다" 화면을 보였다. 사용자는 실패로 알고 네 번 더 시도했다.
3. MCP `connect`·`disconnect` 접속 기록 1,190건의 `client`가 모두 `unknown`이었다. 이 사건은 요청 범위 밖
   (`AccessLogFilter`의 `finally`)에서 써서 요청 자체를 보지 못했다. 그래서 `ua`·`ip_prefix`·`session`도 `none`이었다.
4. `get_notice_detail` 성공 17건이 모두 `refused/OTHER`로 기록됐다. 결과의 도메인 필드 `status`(공지 상태 `진행`)를
   envelope status로 읽었다.
5. `/mcp` 거부(`rate_limit_exceeded`) 447건 중 428건이 2026-12-09 11:00~13:59Z였다. 같은 시간 initialize는 거의
   모두 `antigravity-client`였다. 이 클라이언트는 transport를 한 번에 여러 개(최대 4개 동시) 열었고 도구 호출은 한 번도
   하지 못했다. 거부는 분당 수십 건이라 120/분 규칙보다 per-IP 동시 4 규칙과 맞는다. 다만 로그 줄에 규칙 종류가 없어서
   확정하지는 못한다. listening GET은 transport마다 lease 하나를 최대 lease 수명(기본 5분)까지 잡는다.

## 결정

1. **같은 사용자의 자료 읽기는 거절하지 않고 차례를 기다린다.**
   - 사용자당 동시 1개, 전체 2개, PDF 1개는 그대로다. 학교 서버 예절과 힙 한도(ADR 0103)는 바뀌지 않는다.
   - 사용자별 공정 세마포어로 차례를 기다린 뒤 전체 슬롯을 기다린다. 두 대기를 합쳐 `queue-timeout`
     (`SSUAI_LMS_READ_QUEUE_TIMEOUT`, 기본 45초)을 넘으면 `BUSY`다.
   - 45초는 흔한 MCP 클라이언트 요청 timeout 60초보다 짧다. 평소 한 문서는 몇 초라 10개 묶음이 차례로 끝난다.
   - 사용자별 항목은 쥐거나 기다리는 요청이 있을 때만 있다. 그래서 map이 사용자 수만큼 자라지 않는다.
   - 한 사용자가 쥐거나 기다리는 읽기는 16개까지다. 그 위는 바로 `BUSY`다. 기다리는 요청은 servlet 스레드를 잡기 때문이다.
   - 차례를 받으면 캐시를 다시 본다. 같은 자료를 거듭 부른 요청은 앞 요청이 채운 캐시를 읽고 다시 내려받지 않는다.
     그래서 차례는 추출 스레드와 캐시를 쓰는 요청 스레드가 둘 다 끝나야 넘어간다.
   - 전: 같은 사용자의 두 번째 읽기 대기 0초(즉시 `BUSY`), 전체 슬롯 대기 5초. 후: 차례·슬롯 대기 합 45초.
     PDF 슬롯 대기는 5초(`acquire-timeout`) 그대로다.
2. **쓴 `state`로 다시 온 콜백에는 그 한 번의 결과를 보여 준다.**
   - `consume`이 `state`를 가져가면 그 hash를 메모리에 `IN_PROGRESS`로 적는다. 콜백이 끝나면 `LINKED` 또는
     `FAILED`가 된다. 기록은 `state-ttl`(10분) 동안, 최대 1,000개 둔다. 원래 `state` 값은 두지 않는다.
   - 다시 온 요청은 로그인하지 않는다. `IN_PROGRESS`면 최대 3초 기다려 결과를 본다. 기다리는 요청은 인스턴스 전체에서
     8개까지다. 그 위는 기다리지 않고 "처리 중" 화면을 받는다(같은 `state`를 수백 번 보내도 스레드를 다 잡지 못한다).
     - `LINKED`: "이미 인증이 완료되었습니다"
     - `FAILED`: "이 링크는 이미 사용되었고 로그인에 실패했습니다"
     - 아직 진행 중: "로그인을 처리하고 있습니다"
   - 세션 id, 학번, 이름은 이 화면에 나오지 않는다. 로그인 메트릭에도 세지 않는다.
   - 도서관 콜백(JSON)은 `LINKED`면 200, 그 밖은 `STATE_ALREADY_USED`(400), `LOGIN_IN_PROGRESS`(409)다.
   - 1회용 보장은 그대로다. DB 행 삭제로 한 요청만 이기고, 진 요청은 어떤 경우에도 로그인 경로에 들어가지 않는다.
3. **접속 기록의 MCP `client`는 클라이언트가 밝힌 이름이다.**
   - `connect`는 initialize 요청 본문 앞 16 KiB에서 `params.clientInfo.name`을 읽는다. 도구 호출은 exchange의
     `clientInfo`를 쓴다. `disconnect`는 그 transport가 연결할 때 적은 이름을 쓴다. 이 기억은 LRU 4,096개다.
   - 값은 소문자로 바꾸고 `[a-z0-9._/-]` 밖은 `_`로 바꾸고 32자(열 너비)에서 자른다. 없으면 `unknown`이다.
   - Micrometer 태그는 바꾸지 않는다. 계속 닫힌 집합(`claude`, `chatgpt`, `other` 등)이다.
   - `connect`·`disconnect`는 이제 그 요청으로 쓴다. 그래서 `ua`·`ip_prefix`·위치·`session`이 다른 사건과 같은 규칙으로 채워진다.
4. **envelope status는 대문자 토큰만이다.** 결과 맨 위 `status`·`code`가 `[A-Z][A-Z0-9_]*`가 아니면 `NONE`(ok)이다.
   현재 그런 도메인 필드는 `NoticeDetailResponse.status` 하나다.
5. **`/mcp` 요청 제한 기본값을 gateway에 맞추고, listening GET에는 따로 작은 한도를 둔다.**

   | 설정 | 전 | 후 | 환경변수 |
   | --- | --- | --- | --- |
   | per-IP 분당 요청 | 120 | 600 | `SSUAI_RATELIMIT_MCP_PER_MINUTE` |
   | per-IP 동시 (GET 포함) | 4 | 16 | `SSUAI_RATELIMIT_MCP_CONCURRENT_PER_IP` |
   | per-IP listening GET | (따로 없음) | 4 | `SSUAI_RATELIMIT_MCP_STREAMS_PER_IP` |
   | global 동시 | 64 | 160 | `SSUAI_RATELIMIT_MCP_CONCURRENT_GLOBAL` |

   - 한 IP가 여러 학생을 나르는 gateway일 수 있다(Kakao PlayMCP의 `mcp-gateway`, Claude.ai connector).
     한 IDE가 transport마다 listening GET을 잡고 도구도 병렬로 부를 수도 있다(결정 1의 10개 묶음은 lease 10개).
     동시 4는 이런 정상 사용을 막는다.
   - listening GET은 lease를 최대 5분 잡는다. 그래서 IP당 4개로 따로 묶는다. GET은 두 한도를 모두 잡는다.
     도구 호출(POST)은 IP당 16까지라, global 160을 채우려면 출처가 10개 필요하다.
   - SSE GET은 async라 Tomcat 스레드를 잡지 않는다. 동기 도구 호출이 160개여도 Tomcat 스레드 200개 중 40개가
     REST와 로그인 콜백에 남는다. pod 보호는 global 160과 학교별 상류 제한기가 한다.
   - 600/분은 평균 10 req/s다. 공개 도구는 캐시와 상류 제한기 뒤에 있다. MCP 경로에는 LLM 비용이 없다.
   - 거부 로그는 `event=rate_limit_exceeded route=/mcp rule=rate|concurrency`다. IP는 계속 남기지 않는다.
   - 위 환경변수로 되돌릴 수 있다(예전 값: 120, 4, 4, 64).
6. **MCP 도구 오류 로그에는 오류 문장을 남기지 않는다.** `mcp tool error tool=… message_length=…`만 남긴다.
   도구 오류 문장은 호출 인자(학과, 분류, 좌석 번호 등)를 담는다. 도구 인자는 저장하지 않는다는 약속을 지킨다.
   rusaint 오류는 파서·화면 요소 설명이라 첫 줄을 남긴다. 다만 다음 순서로 처리한다.
   - 1,000자에서 먼저 자른다. 정규식 비용이 입력 크기에 묶인다.
   - `key=value`와 JSON `"key":"value"` 꼴의 비밀 값, 긴 불투명 문자열, 8자리 이상 숫자(학번)를 가린다.
   - 마지막으로 200자에서 자른다.

## 검토한 대안

- 읽기: 사용자당 동시 수를 2로 올리기. 한 사용자가 전체 슬롯을 다 쓰고 LMS에 병렬 다운로드를 보낸다. 쓰지 않았다.
- 콜백: 쓴 `state` 행을 지우지 않고 표시만 하기. DB 스키마가 바뀌고 1회용 판정이 복잡해진다. 단일 인스턴스 운영이라 메모리로 충분하다.
- 클라이언트 이름: 알려진 이름 목록만 남기기(UA 방식). directory crawler 같은 새 클라이언트를 구분하려는 목적에 맞지 않는다.
  값은 길이와 문자를 제한한다(ADR 0107의 "닫힌 집합이거나 길이·문자 제한" 규칙).
- 요청 제한: listening GET을 동시 lease에서 빼기. 끊긴 연결이 lease를 잡던 장애(2026-09-03)의 보호를 약하게 한다. 쓰지 않았다.

## 검증

- `LmsMaterialReadServiceTests`: 한 사용자의 10개 병렬 읽기가 모두 성공하고, 상류 다운로드는 동시에 1개다.
  같은 사용자의 두 번째 읽기는 첫 읽기가 끝날 때까지 기다리고, 다른 사용자는 막히지 않는다. 17번째 읽기는 `BUSY`다.
  같은 자료를 거듭 부른 요청은 한 번만 내려받는다.
- `McpAuthStateStoreTests`·`McpLmsAuthControllerTests`: 재요청은 진행 중이면 기다린 뒤 결과를 본다. 성공은 실패 정산으로
  덮이지 않는다. TTL 뒤에는 잊는다. 재요청은 SSO·연결·메트릭을 부르지 않는다. 9번째 대기는 바로 "처리 중"을 받는다.
- `AccessLogTests`·`AccessEventIntegrationTests`: 실제 MCP 클라이언트의 `connect`·도구·`disconnect`가 `claude-ai`로 남는다.
- `McpToolCallMetricsTests`, `McpToolCallSeamTest`(오류 로그에 인자가 없다).
- `RateLimitFilterTests`: `rule=rate`·`rule=concurrency`를 남긴다. listening GET 한도에 걸린 IP의 도구 호출과 다른 IP의 GET은 통과한다.
- `LogTextTests`: 20만 자 적대 입력이 2초 안에 끝나고 `sToken`이 가려진다. JSON 꼴 비밀과 학번도 가려진다.

## 트레이드오프와 재검토 조건

- 콜백 기록은 인스턴스 메모리다. 재시작 뒤나 다른 인스턴스로 간 재요청은 예전 "만료" 화면을 본다.
  인스턴스가 둘 이상이 되면 `mcp_auth_states` 행으로 옮긴다.
- 기다리는 읽기와 콜백 재요청은 servlet 스레드를 잡는다. 두 대기 모두 시간 상한이 있다.
- 2026-12-09 거부가 동시 규칙이었다는 판단은 추정이다. 새 로그의 `rule`로 확인한다. `rule=rate`가 gateway에서
  보이면 분당 값을 다시 정한다.
- MCP `client` 값은 클라이언트가 정한다. 같은 이름을 흉내 낼 수 있으므로 신원이 아니라 분류용이다.
