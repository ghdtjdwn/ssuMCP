# ADR 0104 — Kafka와 무관한 사용량 메트릭

- 상태: 채택 (2026-12-02)
- 관련: 0069(관측성 3축), 0089(Kafka broker), 0090(tool-call event pipeline), 0091(intent bus Kafka),
  0101(단일 VM), 0102(MCP SDK 2 전환)

## 배경

운영자가 알고 싶은 것은 네 가지다. 사용자가 몇 명인지, 어떤 MCP 도구와 학교 시스템을 어떤 클라이언트가
얼마나 쓰는지, 실패가 우리 쪽·학교 쪽·로그인 필요 중 어디서 나는지, 로그인 시작이 성공으로 얼마나 이어지는지다.
backend는 이미 `/actuator/prometheus`(management port 8081)를 내보내고, 같은 Docker 네트워크의 수집기가
30초마다 읽는다.

지금까지 도구 호출 신호는 ADR 0090의 Kafka 이벤트 → `mcp.toolcall.audit` 로그 하나였다.

- `ssuai.kafka.enabled=true`일 때만 wrapper가 설치됐다.
- `isError=true`만 실패로 셌다. 개인 도구는 `AUTH_REQUIRED`, `UPSTREAM_*`를 `isError=false`
  envelope으로 돌려주므로 그런 실패는 보이지 않았다.
- 어떤 클라이언트가 불렀는지 기록하지 않았다.

단일 VM(ADR 0101)에서 broker는 메모리 512 MiB를 쓴다. 소비자는 같은 JVM의 로그 하나이고, intent bus의
replica 간 fan-out 목적도 인스턴스가 하나가 되면서 사라졌다. 운영자는 이 메트릭이 배포된 뒤
`SSUAI_KAFKA_ENABLED`와 `SSUAI_KAFKA_INTENTBUS_ENABLED`를 끄고 broker를 멈추기로 했다.

## 결정

1. 모든 MCP 도구 호출을 조건 없이 두 meter에 기록한다. `McpServerConfig`가 모든 tool spec의 call handler를
   감싼다. Kafka producer가 있으면 기존 이벤트도 같은 자리에서 그대로 낸다(이벤트 `outcome` 의미는 바꾸지 않는다).
   - 지연시간: timer `mcp.tool.calls{tool, outcome}`. bucket이 붙는 meter라 라벨을 적게 둔다.
   - 세부 분류: counter `mcp.tool.results{tool, outcome, status, client}`. 조합당 series 1개다.
   - `status`: 결과 첫 text content의 최상위 `status`, 없으면 `code` 문자열이다. 결과의 앞 64K 문자만
     Jackson streaming parser에 넘기므로 결과 크기와 무관하게 작업량이 제한된다. 64K 뒤에 있는 status는
     보지 않는다(현재 envelope은 `status`가 첫 필드다). 알려진 값이 아니면 `OTHER`, envelope이 없으면 `NONE`,
     `isError=true`나 예외면 `ERROR`다.
   - `outcome`: `ERROR`면 `error`, `OK`/`NONE`/`LOGIN_STARTED`면 `ok`, 나머지 envelope은 `refused`다.
     `get_auth_status`·`logout_all`을 세션 없이 부르면 정상 안내인데도 `NO_SESSION`이라 `refused`로 잡힌다.
     `logout_provider`가 잘못된 provider에 `isError` 없이 `"status":"ERROR"`를 돌려주면 `error`로 잡힌다.
     대시보드의 실패율에서는 이 조합을 감안한다.
   - `client`: MCP `initialize`의 `clientInfo.name`을 소문자로 보고 `ssuagent`, `claude`, `chatgpt`,
     `cursor`, `other`, `unknown`으로 나눈다.
2. 호출 단위 감사 로그 `mcp.toolcall.audit`를 Kafka와 무관하게 호출마다 한 줄 남긴다. Kafka producer가
   있으면 지금처럼 consumer가 쓰고, 없으면 같은 wrapper가 같은 logger 이름과 같은 필드(`toolName`,
   `requestId`, `durationMs`, `outcome`=`ok|tool_error|exception`, `timestampEpochMs`)로 직접 쓴다. 두 경로는
   `ToolCallAuditLog` 하나를 공유하므로 형식이 갈라지지 않는다. ADR 0090의 개인정보 규칙(도구 인자·결과·토큰·
   사용자 ID 없음)은 두 경로에 똑같이 적용된다. Kafka가 켜져 있으면 wrapper는 직접 쓰지 않아 중복 줄이 없다.
3. 학교 시스템 connector 호출도 두 meter에 기록한다.
   - 지연시간: timer `connector.calls{system, operation}`. 장애 때의 timeout도 이 분포에 그대로 드러난다.
   - 결과: counter `connector.results{system, operation, outcome}`.
   - `com.ssuai.domain..*Connector` interface를 구현한 bean을 `BeanPostProcessor`가 Spring AOP JDK proxy로
     감싼다. 모든 connector가 interface로 주입되고(구현 class 주입 0건), 예외는 같은 객체로 다시 던지며,
     connector 안의 Resilience4j 배선은 건드리지 않는다. Spring AOP proxy라서 `@MockitoBean` 검증도 그대로
     동작한다. JDK proxy는 interface가 선언하지 않은 checked 예외(sneaky throw)를
     `UndeclaredThrowableException`으로 바꾸므로, 새 connector도 지금처럼 unchecked 예외만 던지거나 던지는
     예외를 선언해야 한다.
4. 로그인 퍼널 counter `auth.start`, `auth.login`을 웹·MCP 로그인 controller에서 센다. callback이 예외로
   끝나도 `failure`로 센다.
5. `ssuai.users.registered`, `ssuai.users.login.today`, `mcp.sessions.active` gauge를 5분마다 `count(*)`
   세 번으로 갱신한다. scrape는 캐시된 값만 읽는다. 쿼리마다 5초 statement timeout을 둔다(갱신은 기본
   scheduler 스레드를 다른 작업과 나눠 쓴다). 갱신이 실패하면 세 값 모두 NaN으로 바꿔 오래된 값이 현재 값처럼
   보이지 않게 한다. 커넥션 풀에서 커넥션을 얻는 대기는 이 timeout에 포함되지 않는다(Hikari 설정을 따른다).
6. 라벨 규율: 사용자 ID, 세션 ID, 학번, 콘텐츠 ID, URL, 자유 텍스트를 라벨에 넣지 않는다. 라벨 값은 모두
   코드에 정의된 닫힌 집합이다. 코드에서 오는 `tool`과 `operation`에는 `MeterFilter`로 값 100개 상한을
   둔다(`mcp.tool.`·`connector.`로 시작하는 meter 전체). 두 timer의 bucket은 `100ms,500ms,1s,3s,10s,30s`로
   고정하고 percentile histogram은 쓰지 않는다.

### series 예산

수집 대상은 active series 10k가 상한인 무료 요금제다. timer는 태그 조합 하나에 series 10개(bucket 6 + `+Inf` +
count + sum + max), counter는 1개를 쓴다. Micrometer의 Prometheus registry에는 timer의 `_max`만 끄는 설정이
없어 남겨 두었다. 더 줄여야 하면 수집기에서 `*_seconds_max`를 버린다.

| meter | 최악의 경우 계산 | series |
| --- | --- | --- |
| `mcp.tool.calls` | 도구 53 × outcome 3 × 10 | 1,590 |
| `mcp.tool.results` | 도구별로 실제 나올 수 있는 (tool, status) 약 295쌍 × client 6 | 약 1,770 |
| `connector.calls` | connector interface 메서드 34 × 10 | 340 |
| `connector.results` | 메서드 34 × outcome 9 | 306 |
| `auth.start`, `auth.login`, gauge 3개 | 6 + 12 + 3 | 21 |
| 합계 | | 약 4,030 |

기존 series 약 900개를 더하면 최악 약 4.9k다. 처음 구성(status·client를 timer에 둠)의 최악은 `mcp.tool.calls`만
약 17.7k였다. `mcp.tool.results`의 이론상 상한(도구 53 × status 24 × client 6 = 7,632)은 도구가 내지 않는
status 조합까지 센 값이라 실제로는 닿지 않는다.

라벨 계약 표는 [architecture.md §9](../architecture.md#9-로깅-및-관찰성)에 있다.

## Kafka를 끄면 달라지는 것

두 flag가 false면 다음과 같다.

- `ToolCallEventProducer`·consumer bean이 생기지 않는다. `mcp.toolcall.audit` 줄은 wrapper가 요청 스레드에서
  직접 쓰므로 호출마다 그대로 남는다(Kafka 경로와 달리 큐가 없어 버려지지 않는다). JSON 로그에는 요청
  스레드의 MDC 필드(`requestId`, `traceId`)가 함께 붙는다.
- `mcp.toolcall.event{result=sent|dropped_queue_full|dropped_error}` counter는 Kafka 전달 상태를 세는
  지표라서 Kafka가 꺼지면 나오지 않는다. 호출 수는 `mcp.tool.results`(또는 `mcp.tool.calls`의 count)가 대신한다. 직접 쓰는 감사 줄은 버려지는
  경로가 없으므로 대응하는 drop counter를 두지 않는다.
- intent-status bus는 `LibraryRedisConfiguration`의 fallback인 `RedissonLibraryIntentStatusBus`(Redis
  RTopic)로 돌아간다. 좌석 대기·예약 실행은 PostgreSQL outbox와 LISTEN/NOTIFY wake로 돌므로 Kafka와 무관하다.
  RTopic은 같은 JVM 구독자에게도 전달되므로 단일 인스턴스에서 SSE 알림은 그대로 간다.
  Kafka flag를 끈 채로 `ssuai.library.redis.enabled=false`(env `SSUAI_LIBRARY_REDIS_ENABLED`, 기본 true)까지
  두면 bus가 noop이 되어 웹의 SSE 상태 알림이 오지 않는다. 예약 자체는 진행된다.
  intent SSE 구독은 기동 때 Redis에 붙으므로, 좌석 SSE와 같이 기동 시 Redis가 필요하다.
- Kafka 코드와 설정은 지우지 않는다. 여러 인스턴스로 돌아가면 flag로 다시 켠다.

## 트레이드오프와 재검토 조건

- `isError=true` 결과의 원인(입력 오류인지 학교 장애인지)은 `mcp.tool.results`에서 구분하지 않는다.
  학교 쪽 원인은 `connector.results`에서 본다.
- 지연시간 분포는 도구는 status·client별로, connector는 outcome별로 나누어 볼 수 없다. 필요해지면 그 라벨을
  붙인 timer를 따로 추가하고 series 예산을 다시 계산한다.
- `ssuai.users.registered`는 웹 u-SAINT 로그인으로 생긴 `students` 행 수다. MCP로만 쓰는 사용자는 세지
  않는다. `mcp.sessions.active`는 만료되지 않은 MCP 인증 세션 수(최대 7일)이며 지금 연결 중인 수가 아니다.
- ssuAgent가 `clientInfo.name`을 기본값(`fastmcp`)으로 보내는 동안 in-house agent 호출은 `other`로 잡힌다.
- 새 도구나 connector가 닫힌 집합 밖의 status를 내면 `OTHER`로 모인다. `OTHER`가 늘면 집합에 추가한다.
- envelope status는 대문자 토큰(`[A-Z][A-Z0-9_]*`)만이다. 결과 맨 위의 `status`·`code`가 그 모양이 아니면
  (예: `get_notice_detail`의 공지 상태 `진행`, 빈 문자열) envelope가 아닌 도메인 필드로 보고 `NONE`(ok)으로 센다(ADR 0109).
