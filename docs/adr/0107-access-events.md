# ADR 0107 — 접속 기록: 누가, 언제, 어디서, 무엇을

- 상태: 채택 (2026-12-03)
- 관련: 0072(DB 보존 기간), 0080(요청 횟수 제한과 신뢰 proxy 수), 0090(도구 호출 감사 로그),
  0098(MCP 세션 해석), 0104(사용량 메트릭), ssuAgent ADR 0028(사용량 원장과 가명 `user_ref`)

## 배경

운영자는 ssuAI와 ssuMCP에 누가, 언제, 어디서, 어떤 클라이언트로 접속해 무엇을 했는지 알아야 한다.
지금 있는 기록으로는 알 수 없다.

- `mcp.toolcall.audit`(ADR 0090)에는 도구, 요청 ID, 시간만 있다.
- REST 요청은 남지 않는다.
- 메트릭에는 신원을 일부러 넣지 않았다(ADR 0104). 이 원칙은 유지한다.

운영자의 결정은 다음과 같다. 웹 앱의 개인정보 처리 안내는 이 결정을 따로 알린다.

- 접속 기록은 **이 서비스의 DB에 1년** 보관한다. 학번, 이름, 학과가 들어 있어 누구의 기록인지 알 수 있다.
- 외부 로그 저장소(Grafana Cloud, 일본 지역)로 보내는 줄에는 **가명 ref만** 넣는다. 학번, 이름, 원시 IP는 넣지 않는다.
- 위치는 IP로 찾은 국가, 도시, 통신사와 잘린 주소(IPv4 /24, IPv6 /48)까지만 남긴다. **원시 IP는 어디에도 쓰지 않는다.**

## 결정

### 1. 한 사건, 두 모습

요청 하나, 도구 호출 하나, 로그인, MCP 세션 변화, 로그아웃마다 `AccessEvent` 하나를 만든다. 이 사건은 두 곳에 남는다.

| | DB 행 `access_events` | 로그 줄 `ssuai.access` |
|---|---|---|
| 신원 | `student_id`, `name`, `major`, `user_ref` | `user`(가명 ref)만 |
| 위치 | 국가, 도시, 도시 중심 좌표, 통신사, `ip_prefix` | 같음 |
| 보관 | 이 서비스의 PostgreSQL, 365일 | 컨테이너 로그(며칠) → Grafana Cloud Loki 14일 |
| 읽는 사람 | 서버의 운영자(psql) | Grafana 대시보드 |

**식별 가능한 기록(학번·이름·학과)은 VM 밖으로 나가지 않는다.** 줄을 만드는 코드(`AccessLog.line`)는 그 필드를 쓰지 않으며,
테스트가 줄에 학번, 이름, 학과, 원시 IP가 없음을 고정한다.

### 2. 기록하는 사건

- `request`: 모든 `/api/**` 요청. `AccessLogFilter`가 JWT·trace·보안 필터 바깥에서 기록한다.
  - `action`은 Spring이 고른 경로 템플릿(`GET /api/notices/{id}`)이다.
  - 구체적인 경로와 query string은 쓰지 않는다. 일치하는 경로가 없으면 `UNMATCHED`다.
- `tool`: 모든 MCP 도구 호출. 도구 wrapper가 메트릭과 같은 분류(outcome·status·client)로 기록한다.
- `login`: 웹 SSO와 MCP 인증의 결과(provider별). `AuthMetrics.result`가 기록한다.
- `session`: MCP 인증 세션 생성(`create`), MCP transport 연결(`connect`)과 종료(`disconnect`).
  - `connect`는 `Mcp-Session-Id` 없이 들어온 POST의 응답에 새 `Mcp-Session-Id`가 생길 때만이다(`initialize`).
    같은 transport로 계속 호출하는 클라이언트는 한 번만 남는다(테스트로 고정).
  - `disconnect`는 `DELETE /mcp`다.
- `logout`: 웹 로그아웃, 도서관 세션 해제, `logout_provider`·`logout_all`.
- 기록하지 않는 것
  - actuator(health, metrics scrape): 운영에서는 별도 관리 포트라 필터에 닿지 않는다. 같은 포트일 때도 `/api/**`와 `/mcp`만 본다.
  - `/mcp`의 `GET` SSE, `initialize`·`tools/list` 같은 프로토콜 요청: 도구·세션 사건과 겹친다.
  - `/mcp`에서는 `Mcp-Session-Id`, `User-Agent`, `X-Forwarded-For` 헤더만 읽는다. 본문과 다른 헤더는 읽지 않는다.

### 3. 신원

- 웹 요청: JWT의 학번(`JwtAuthFilter` 요청 속성).
- MCP 요청에는 학번이 없다.
  - 로그인이 MCP 세션을 연결할 때 확인된 학번을 `mcp_sessions.student_id`(V18)에 적는다.
  - **이 열을 쓰는 것은 SmartID가 확인한 학번뿐이다.** MCP u-SAINT·LMS 로그인 성공과, 웹(JWT)이 발급한 MCP 세션이다.
    - 도서관 로그인 ID는 사용자가 입력한 값이라 확인된 신원이 아니다. 열을 쓰거나 바꾸지 않는다.
    - 도서관 로그인 사건 자체도 그 요청·세션이 이미 가리키는 사람으로 남는다.
    - 그래서 u-SAINT(A)로 로그인한 세션에 다른 사람의 도서관 ID를 넣어도 이후 기록은 A다(테스트).
  - 도구 호출은 그 세션(명시 `mcp_session_id` 또는 transport 바인딩)의 학번을 읽는다.
    - 세션당 1분 캐시라 조회는 세션마다 1분에 한 번 이하다.
    - 조회는 별도 스레드에서 한다. 요청 스레드는 최대 200 ms만 기다리고, 넘으면 캐시에 있던 값으로 기록한다.
      조회는 계속 진행되어 다음 기록부터 반영된다.
  - u-SAINT·LMS 연결이 하나도 남지 않으면(로그아웃, 연결 해제) 이 열을 비운다.
    MCP 로그아웃 도구는 그 세션의 캐시도 바로 비운다. 로그아웃 사건 자체는 그 사람으로 남는다.
  - 이 열은 `mcp_sessions` 행과 함께 세션 만료 때 사라진다.
- 이름과 학과는 요청 경로에서 찾지 않는다. DB 기록기가 묶음마다 다음 순서로 채운다.
  1. 같은 묶음의 로그인 사건이 가져온 프로필(MCP u-SAINT 로그인 결과, LMS 로그인의 Canvas 이름)
  2. `students` 테이블(SmartID로 확인된 모든 로그인 때 갱신)
  3. 그 학번의 가장 최근 기록
  - 셋 다 없으면 이름과 학과는 비어 있고 학번만 있다.
- 2026-12-15 보완: 운영 기록에서 LMS로만 로그인한 MCP 사용자 2명의 이름이 비어 있었다.
  - 원인: `students`는 웹 u-SAINT 로그인만 갱신했다. MCP u-SAINT 로그인은 프로필을 사건에만 실었고,
    LMS 로그인(웹·MCP)은 학번만 넘겼다.
  - 변경: 확인된 로그인이 프로필을 가져오면 `AuthMetrics`가 `students` 행을 갱신한다(`StudentService.recordLogin`).
    비어 있는 값은 저장된 값을 지우지 않는다. LMS 로그인은 로그인 직후 Canvas `/users/self`의 `name`을 한 번 읽는다.
  - Canvas는 학과를 주지 않는다. LMS로만 로그인한 사람의 학과는 u-SAINT로 한 번 로그인할 때까지 비어 있다.
  - 이름 조회나 저장이 실패해도 로그인은 그대로 성공한다. 이름 없는 첫 로그인은 `students` 행을 만들지 않는다(이름 열이 필수).
  - 도서관 로그인 id는 사용자가 입력한 값이라 이 경로를 타지 않는다.
- 가명 `user_ref` = `u:` + HMAC-SHA256(키, `"usage-ref:v1:" + 학번`)의 앞 16 hex.
  - ssuAgent 사용량 원장의 ref와 바이트 단위로 같다. 키는 ssuAgent `USAGE_HMAC_KEY`와 같은 값을
    `SSUAI_USAGE_HMAC_KEY` 또는 `SSUAI_USAGE_HMAC_KEY_FILE`로 받는다. 테스트가 ssuAgent 코드로 계산한 값을 고정한다.
  - 키가 없어도 서비스는 뜬다. 이때 `user`는 모두 `anon`이고, DB 행에는 학번이 그대로 남는다.
- `session` = `s:` + HMAC(키, `"access-session:v1:" + 범위`)의 앞 16 hex. 같은 방문을 묶는 용도다.
  - 범위: MCP는 인증 세션 id, 없으면 transport id다. 웹은 로그인 사용자면 학번과 오늘 날짜(KST)다.
  - 로그인하지 않은 웹 요청은 `ip_prefix`(/24, /48)·UA 요약·날짜다. **전체 IP는 쓰지 않는다.**
    - 같은 줄에 `ip_prefix`와 `ua`가 있다. 전체 IP로 만들면 키를 가진 쪽이 마지막 옥텟 256개를 대입해 IP를 되찾을 수 있다.
    - 대가: 같은 /24에서 같은 종류의 브라우저로 같은 날 접속한 사람은 한 세션으로 합쳐진다.
      익명 방문은 DB에 일별 수로만 남으므로, 이 ref는 Grafana에서 대략적인 방문 묶음을 보는 용도다.
  - 공유 키가 없으면 프로세스마다 무작위 키를 쓴다.

### 4. 위치: 앱 안에서 찾고 원시 IP는 버린다

- 클라이언트 IP는 요청 횟수 제한과 같은 `ClientIpResolver`(신뢰 proxy 수 기준, ADR 0080)로 정한다.
  인터넷에서 위조한 `X-Forwarded-For` 앞부분은 믿지 않는다.
- `AccessGeo`가 그 주소를 로컬 DB-IP Lite 파일(City, ASN)에서 찾는다.
  - 국가 코드, 도시 이름(영문), 도시 중심 좌표(소수 둘째 자리), 통신사(ASN 조직명)를 얻는다.
  - 사설·루프백 주소는 찾지 않는다.
  - 라이브러리는 `com.maxmind.db:maxmind-db`(Apache-2.0, 의존성 없음)다.
    파일은 memory-map이라 heap을 쓰지 않고, 조회는 메모리 안에서 끝난다.
  - DB는 [DB-IP](https://db-ip.com) Lite다. 계정 없이 받을 수 있고 라이선스는 CC BY 4.0이다.
    출처 표시 「IP Geolocation by DB-IP」는 운영 대시보드에 둔다.
  - 파일 경로는 `SSUAI_ACCESS_GEOIP_CITY_DB`, `SSUAI_ACCESS_GEOIP_ASN_DB`이고 둘 다 선택이다.
    없으면 위치 필드가 `none`이고 서비스는 그대로 돈다.
  - 월 1회 갱신 스크립트가 파일을 원자적으로 바꾸면, 한 시간 안에 재시작 없이 새 파일을 읽는다.
- 주소 자체는 `ip_prefix`(IPv4 `/24`, IPv6 `/48`)로만 남는다. 원시 IP는 DB 행에도, 로그 줄에도 없다.
- `via`는 사람의 위치가 아닌 주소를 구분한다.
  - `internal`: `X-Forwarded-For` 없이 사설망에서 온 요청. 사내 agent나 서버 자신이다.
  - `proxy`: 호스팅 플랫폼 헤더(`x-vercel-*`)가 있는 요청. 웹 앱의 서버 쪽 호출이다.
  - `server`: 브라우저가 아닌 클라이언트. MCP 커넥터 호스트, 스크립트, 사용자 PC의 MCP 클라이언트가 섞인다.
  - `direct`: 브라우저.
  - `proxy` 헤더는 위조할 수 있다. 위조해도 그 사람의 위치가 가려질 뿐이라 안전한 방향이다.

### 5. DB 기록: 요청을 막지 않는다

- `AccessEventStore.offer`는 막지 않고 예외를 던지지 않는다.
  - 크기 20,000의 큐에 넣는다. 큐가 차면 버리고 `access_events_dropped_total{reason="queue_full"}`을 올린다.
  - 기록 스레드 하나가 1초마다 최대 500행씩 batch insert 한다. 실패한 묶음은 버리고 `reason="db_error"`로 센다.
  - 저장한 수는 `access_events_stored_total`이다. 대시보드는 둘의 비율로 손실을 보여 준다.
- **로그인하지 않은 REST 요청은 사건마다 저장하지 않는다.** KST 날짜별로 `access_anon_daily`에 센다.
  - 열은 날짜, 경로 템플릿, 결과, `via`, 클라이언트, 국가다.
  - 공개 페이지, 크롤러, 스캐너가 큰 테이블을 채우지 못한다. 열이 닫힌 집합이라 하루 행 수에 상한이 있다.
  - 키가 20,000개를 넘으면 더 세지 않고 `reason="anon_keys_full"`로 센다.
- 로그인한 요청, 모든 MCP 도구 호출, 로그인, 세션, 로그아웃은 사건마다 저장한다.
  익명 MCP 도구 호출도 저장한다. MCP는 `initialize`를 거쳐야 하고 요청 횟수 제한을 받는다.
- 로그 줄은 logback `AsyncAppender`(큐 4096, `neverBlock`)로 쓴다. 큐가 차면 줄을 버린다.

### 6. 저장 형식과 양

- 열 이름은 접속 사건 계약과 같다. 가명 열만 `user_ref`다(`USER`는 SQL 예약어).
  ssuAgent의 `agent_access_events`도 같은 이름을 써서 두 테이블을 같은 SQL로 읽는다.
- 인덱스
  - `ts`: PostgreSQL BRIN. 행이 시간순으로 들어와 수 KB로 기간 조회와 보존 삭제를 받친다.
  - `(student_id, ts)`(학번 있는 행만), `(user_ref, ts)`: 한 사람의 기록.
- 크기: PostgreSQL 16에서 20만 행을 넣어 쟀다. 행당 433바이트다(본문 282, 인덱스 147).

| 가정 | 하루 행 | 하루 크기 | 1년 |
|---|---|---|---|
| 평소: 하루 100명 × 30건 | 3,000 | 약 1.3 MB | 약 0.5 GB |
| 붐빔: 하루 1,000명 × 30건 | 30,000 | 약 13 MB | 약 4.7 GB |

  - VM 디스크는 48 GB이고 73 %를 쓴다(여유 약 13 GB). 붐비는 날이 1년 내내 이어지면 여유의 3분의 1을 쓴다.
  - 그 전에 줄이려면 `SSUAI_RETENTION_ACCESS_EVENT_DAYS`를 낮춘다.
  - PostgreSQL 메모리(512 MiB)에는 묶음 insert만 더해진다. 평소 1년의 인덱스는 약 160 MB다.
- 보존: `DataRetentionJob`이 매일 04:30 KST에 365일보다 오래된 `access_events`와 `access_anon_daily`를 지운다.
  - 기간은 `ssuai.retention.access-event-days`(`SSUAI_RETENTION_ACCESS_EVENT_DAYS`)로 바꾼다.
  - `access_events`는 문장당 약 10,000행씩 나눠 지운다. 오래 멈췄다 다시 돌아도 한 번에 큰 DELETE가 되지 않는다.
- 한 사람의 삭제 요청: `docs/security.md` §4의 SQL로 그 학번의 `access_events`만 지운다. ssuAgent `forget`과 같은 날 실행한다.
- 마이그레이션: V18은 `SET LOCAL lock_timeout = '5s'`로 시작한다.
  배포 중 이전 컨테이너가 `mcp_sessions`에 긴 트랜잭션을 잡고 있으면, 그 뒤에 요청을 줄 세우는 대신 실패하고 다음 배포에서 다시 돈다.

### 7. 운영자가 읽는 법

- PostgreSQL 뷰(V18)
  - `access_daily_actives`: KST 날짜·서비스별 사람 수, 세션 수, 사건 수
  - `access_monthly_actives`: 월별 사람 수, 사건 수
  - `access_people`: 학번별 최근 이름·학과, 처음·마지막 접속, 접속한 날 수, 사건 수
- 예시 쿼리는 `docs/security.md` §4에 있다. 서버에서 `psql`로 읽는다.
- **Grafana에 1년 기록을 붙이는 것은 권하지 않는다.**
  - 붙이려면 VM에 Grafana private data source connect 에이전트를 띄우고, 이 뷰만 읽는 역할을 만들어야 한다.
  - 메모리: 에이전트가 수십 MB를 더 쓴다. 이 VM은 이미 메모리가 빠듯하다.
  - 노출: 에이전트는 Grafana Cloud가 이 DB에 SQL을 보낼 수 있는 터널이다.
    대시보드가 이름과 학번을 조회하면 그 결과가 Grafana Cloud(국외)를 지난다. 「식별 기록은 VM 밖으로 나가지 않는다」와 맞지 않는다.
  - 비용은 무료 요금제 안이지만, 위 두 가지가 이득보다 크다.
  - Grafana의 14일 가명 기록으로 「누가 언제 어디서」를 보고, 사람을 특정해야 할 때만 서버에서 뷰를 읽는다.

### 8. 유출 때 드러나는 것

- **DB가 유출되면** `access_events`에서 1년 동안의 학번, 이름, 학과와 각 접속의 시간, 동작 이름, 클라이언트, 대략적 위치(도시·통신사·/24)가 드러난다.
  - 키 유무와 관계없다. 이 테이블은 식별 기록이다.
  - 드러나지 않는 것: 원시 IP, 비밀번호, 토큰, 쿠키, 도구 인자, query string, 도구 결과, 대화 내용, 성적·학적 조회 결과.
- **Grafana Cloud의 로그가 유출되면** 14일 동안의 가명 ref와 같은 접속 정보가 드러난다.
  - 키가 없으면 ref를 사람으로 되돌릴 수 없다. 다만 같은 ref의 행동을 묶어 볼 수는 있다.
  - 키까지 유출되면 학번 후보를 하나씩 대입해 ref를 사람과 맞출 수 있다. 학번 공간이 작기 때문이다.
    그래서 키는 비밀(Secret)로 다루고 ssuAgent와 같은 방식으로 둔다.

## 스키마 (v1)

로그 줄: `kind`, `v`, `ts`, `service`, `type`, `channel`, `user`, `session`, `client`, `provider`, `action`, `outcome`,
`status`, `duration_ms`, `ip_prefix`, `geo_country`, `geo_city`, `geo_lat`, `geo_lon`, `net_org`, `via`, `ua`, `rid`.
DB 행은 같은 값에 `student_id`, `name`, `major`를 더하고 `user`를 `user_ref`로 부른다.
값 집합은 `docs/security.md` §4 「접속 기록」에 있다.
ssuAgent의 `chat` 사건도 같은 계약을 쓰고, 줄 끝에 `tokens`, `cost_usd`를 둘 수 있다.

## 트레이드오프와 재검토 조건

- MCP 세션의 학번은 로그인할 때 적는다.
  - 이 변경 이전에 만들어진 세션은 다시 로그인할 때까지 `anon`이다.
  - 웹 로그아웃이 MCP 세션을 해제한 경우에는 최대 1분 동안 캐시된 학번이 남는다(MCP 로그아웃 도구는 바로 비운다).
- 이름을 찾지 못한 학번(예: LMS로만 로그인한 사용자)은 10분 동안 「모름」으로 캐시한다. 그 학번의 로그인 사건이 오면 바로 다시 찾는다.
- `server`로 표시된 요청의 위치는 사용자 PC일 수도, 커넥터 회사의 데이터센터일 수도 있다. 통신사로 구분한다.
- 큐가 넘치면 기록을 버린다. 실행한 쓰기 동작의 감사 기록(`action_audit`, ADR 0015)을 대신하지 않는다.
- 웹의 익명 세션 ref는 같은 IP와 브라우저의 하루 방문을 한 묶음으로 본다. 공유 IP에서는 여러 사람이 합쳐질 수 있다.
- 붐비는 날이 계속되어 테이블이 3 GB를 넘으면 다시 본다. 로그인한 사용자의 반복 `GET`을 날짜별 집계로 옮기거나 보존 기간을 줄인다.
