# ssuMCP 보안 정책

## 이 문서의 목적

ssuMCP 사용자인 숭실대 학생과, 연동된 프로바이더를 통해 시스템이 접근하는 민감한 학사 데이터를 보호하는 규칙을 정의한다. 이 문서는 다음 사항의 **단일 기준 문서(source of truth)**다:

- 어떤 데이터가 민감하고 어떻게 다뤄야 하는가.
- 로그에 남겨도 되는 것과 절대 안 되는 것.
- 학교 시스템 자격증명을 어떻게 저장하고 사용하는가.
- 학교 상태를 바꾸는 "action" 기능의 실행 조건.

`docs/architecture.md`는 로깅과 자격증명 규칙에 대해 이 문서를 참조한다. 두 문서가 충돌하면 이 문서가 우선한다.

## 비목표

- 침투 테스트 방법론.
- 컴플라이언스 인증(KISA / ISMS 등) — 개인 운영 프로젝트 범위 밖.
- 프로덕션 인시던트 대응 runbook — 이 프로젝트 규모에 맞는 경량 버전만 포함.

---

## 1. 위협 모델 (경량)

이 프로젝트가 진지하게 다뤄야 할 현실적인 위협:

| 위협 | 왜 중요한가 |
|------|-------------|
| 시크릿·쿠키·픽스처의 실수에 의한 커밋 | 학생 프로젝트에서 가장 발생하기 쉬운 실제 인시던트. `.env` 하나 유출되면 끝. |
| 로그를 통한 자격증명 유출 | `log.info("login attempt: " + password)` 한 줄이 치명적. |
| XSS 또는 토큰 유출로 인한 세션·자격증명 탈취 | 사용자 계정과 JWT·세션이 생기면 실제 위협이 된다. |
| 허가되지 않은 "action" 실행 (예: 잘못된 좌석 예약) | action 기능은 실세계에 영향을 미친다. 명시적 확인으로 차단해야 한다. |
| 의존성 취약점 (예: Log4Shell급) | Java·Node 생태계는 정기적으로 CVE가 발생한다. |
| 학교 사이트에 대한 크롤링 남용 | 과도한 부하는 차단이나 그 이상의 결과를 초래할 수 있다. |

이 문서에서 상세히 모델링하지 않는 위협:

- 이 배포 환경에 적합한 경량 제어를 넘어서는 정교한 인프라 타깃 공격. 연동된 개인 데이터는 이미 범위 안에 있으며 아래 규칙을 따라야 한다.
- 숭실대 IT팀 내부자 위협.
- JDK/Node 런타임 자체에 대한 공급망 공격.

---

## 2. 데이터 분류

이 프로젝트가 다루는 모든 데이터는 네 가지 클래스 중 하나에 해당한다. 클래스에 따라 저장, 전송, 로깅, 보존 규칙이 결정된다.

| 클래스 | 예시 | 저장 | 로깅 | 비고 |
|--------|------|------|------|------|
| **공개(Public)** | 오늘 학식, 도서관 도서 목록, 좌석 집계 수치 | 캐시/DB 자유롭게 | 내용 로깅 가능 | 좌석 수는 비개인 데이터이지만, 현재 upstream이 도서관 연동 세션을 요구한다. |
| **개인(Personal)** | ssuAI 계정 이메일, 표시 이름, ssuAI 사용자 ID | DB (평문) | 사용자 ID만 로깅, 이메일·이름 절대 안 됨 | 표준 PII 처리. |
| **개인(Personal)** — 접속 기록 | 학번, 이름, 학과, 접속 시간·동작·대략적 위치 | DB `access_events` (평문, 365일) | 로그 줄에는 가명 ref만 | VM 밖으로 나가지 않는다(ADR 0107). |
| **민감(Sensitive)** | 수업 시간표, 성적, 졸업요건, LMS 과제, LMS 제출물 | DB, 소유자만 접근 | **내용 절대 로깅 안 됨**, "N건 조회" 수치만 가능 | 의료 기록과 동일한 수준으로 취급. |
| **시크릿(Secret)** | u-SAINT·LMS 비밀번호, 장기 세션 쿠키, API 키, 서명 키, 암호화 키 | 환경 변수, KMS, 또는 암호화된 DB 컬럼 | **절대 로깅 안 됨** | 유출 시 즉시 교체. |

경험칙: 확신이 없으면 데이터를 한 클래스 더 높게 취급한다.

---

## 3. 자격증명 및 시크릿 관리

### 저장소에 절대 올려서는 안 되는 것

- 실제 값이 담긴 `.env` 파일.
- 쿠키, 세션 ID, JWT, API 키.
- 로그인된 학교 세션에서 캡처했고 개인 데이터가 포함된 HTML·JSON 픽스처 — 먼저 제거해야 한다.
- 데이터베이스 덤프.
- 학번, 이메일, 성적이 포함된 스크린샷.

`.gitignore`에 명시적으로 포함해야 할 항목: `.env`, `.env.*`, `*.pem`, `*.key`, `secrets/`, `**/application-prod.yml` (실제 값이 아닌 `${ENV_VAR}` 참조만 담긴 경우가 아니라면), `*.dump`, `*.sql.gz`.

### 시크릿이 실제로 존재하는 곳

- **로컬 개발:** 미추적 `.env` 파일 + 환경 변수를 참조하는 `application-dev.yml`. `.env.example` (커밋됨)에 변수명과 빈 값을 적어 새로운 클론이 무엇을 설정해야 하는지 알 수 있게 한다.
- **CI:** GitHub Actions의 저장소 시크릿. 절대 로그에 출력되지 않는다.
- **프로덕션:** 호스트/컨테이너 오케스트레이터의 실제 환경 변수. 프로덕션이 실제가 되면 적절한 시크릿 매니저(AWS Secrets Manager, GCP Secret Manager, 또는 HashiCorp Vault)를 선택한다 — 그 전에는 불필요.

### 필수 환경 변수 (MVP 이후)

| 환경 변수 | 클래스 | 도입 시점 |
|-----------|--------|-----------|
| `SSUAI_DB_URL` / `SSUAI_DB_USERNAME` / `SSUAI_DB_PASSWORD` | Secret | 라이브: prod Postgres 연결. dev/test 기본값은 인메모리 H2 |
| `SSUAI_REDIS_URL` | Secret | 향후 (현재 캐시는 인프로세스 `ConcurrentMap`) |
| 프로바이더별 LLM 키 — `SSUAI_GEMINI_API_KEY`, `SSUAI_GROQ_API_KEY`, ... (10개 프로바이더) | Secret | 라이브 (채팅). 각 선택적; 키 없으면 해당 프로바이더 건너뜀 |
| `SSUAI_JWT_SECRET` | Secret | 라이브: HS256 32바이트 이상; 빈 기본값 = 재시작마다 임시 랜덤이라 prod 토큰도 재시작 시 만료 |
| `SSUAI_CREDENTIAL_ENCRYPTION_KEY` | Secret | 라이브: 프로덕션에서 연동된 SAINT/LMS/도서관 세션 자료 보호 |
| `SSUAI_USAGE_HMAC_KEY` 또는 `SSUAI_USAGE_HMAC_KEY_FILE` | Secret | 접속 기록의 가명 `u:` ref 키(ADR 0107). ssuAgent `USAGE_HMAC_KEY`와 같은 값. 없으면 로그 줄의 사용자 `anon` |
| `SSUAI_ACCESS_GEOIP_CITY_DB`, `SSUAI_ACCESS_GEOIP_ASN_DB` | Config | 접속 위치용 DB-IP Lite 파일 경로(선택). 없으면 위치 `none` |

### 커밋 전 보안 장치

gitleaks가 CI(`.github/workflows/security.yml`)에서 모든 PR과 `main` 푸시에 실행된다. 신뢰도 높은 시크릿 패턴이 발견되면 빌드가 실패한다. 설정은 `.gitleaks.toml`에 있다 (gitleaks 기본 규칙에 문서 파일용 allowlist 추가).

로컬 커밋 전 방어를 위해 lefthook을 설치(`lefthook install`)하면, pre-commit 훅이 `gitleaks protect --staged`를 실행해 시크릿이 커밋에 포함되기 전에 차단한다. CI가 하드 게이트이고, 로컬 훅은 편의 기능이다.

---

## 4. 로깅 규칙 (기준 문서)

`docs/architecture.md` §9은 이 섹션을 따른다. 이 규칙은 모든 레이어(Controller, Service, Connector, MCP tool)에 적용된다.

### 항상 로깅해야 하는 것

- HTTP 메서드, 라우트, 상태 코드, 지연 시간.
- `traceId` (크로스 시스템 상관관계용).
- 커넥터 이름 + 결과: `cache hit | cache miss | connector ok | connector failed`.
- 내부 사용자 ID (ssuAI 계정의 대리 ID) — 학번·이메일·이름은 **절대 안 됨**. 로그에서 사람을 가리키는 값은 접속 기록의 가명 `u:` ref만 쓴다(아래).
  학번·이름이 남는 곳은 DB의 접속 기록 테이블뿐이다.
- 수량과 형태: "12건의 과제 조회"는 가능하지만, 과제 내용은 안 됨.
- 예외 타입과 스택 트레이스 — 단, 아래 카테고리는 제거해야 함.

### 절대 로깅하지 말아야 하는 것

- 비밀번호 (어떤 시스템이든, 어떤 맥락이든, 로그인 실패 시도 포함).
- u-SAINT·LMS·도서관 쿠키, 세션 ID, CSRF 토큰.
- API 키, JWT, 서명 키, 암호화 키.
- 학번, 실명, 전화번호, 주민등록번호.
- 성적이 함께 있는 과목명, GPA, 졸업 상태, 성적 증명 내용.
- LMS 과제 텍스트 (문제, 학생 답안, 제출 파일).
- 자격증명이나 민감 데이터를 처리하는 엔드포인트의 전체 요청 본문 — 안전한 필드의 엔드포인트별 허용 목록만 사용한다.
- 인증된 학교 페이지의 전체 HTML 응답 (위의 모든 내용이 포함되어 있다).
- **MCP 인증 세션**: `mcp_session_id`, `state` (일회용 로그인 토큰), `sToken`, `sIdno`, `loginId`, 프로바이더 `principalKey` (학번 또는 도서관 키). `McpAuthSessionId.fingerprint()` (SHA-256 앞 8자리 hex)만 로깅한다.
- **MCP 인증 실패**: upstream 예외의 `.getMessage()`가 사용자 대상 HTML·JSON 에러 메시지에 포함되어서는 안 된다. 정적 안전 문자열을 사용한다.

### 접속 기록 (ADR 0107)

누가·언제·어디서·무엇을 했는지는 일반 로그가 아니라 접속 기록으로만 남긴다. 한 사건이 두 곳에 남는다.

- **무엇을 모으는가**: 학번, 이름, 학과, 그리고 접속마다 시간, 동작(도구 이름 또는 API 경로 템플릿), 결과, 클라이언트 종류,
  IP로 찾은 국가·도시·통신사와 잘린 주소(IPv4 /24, IPv6 /48).
- **왜**: 서비스를 누가 언제 어디서 쓰는지 알고, 오용과 장애를 조사하기 위해서다.
- **어디에, 얼마나**
  - 이 서비스의 PostgreSQL `access_events`: 학번·이름·학과 포함, **1년(365일)**. 식별 기록은 VM 밖으로 나가지 않는다.
  - 로그 줄 `ssuai.access` → Grafana Cloud(일본 지역) Loki: **가명 ref만**, 14일. 학번·이름·학과·원시 IP는 없다.
  - 로그인하지 않은 REST 요청은 사건마다 저장하지 않고 날짜별 수(`access_anon_daily`)만 1년 둔다.
- **어디에도 모으지 않는 것**: 원시 IP, 비밀번호, 토큰, 쿠키, `mcp_session_id` 값, 도구 인자와 결과, query string,
  구체 경로의 ID, 요청·응답 본문, 대화 내용, 성적·학적 조회 결과, 과목·파일 이름, 다른 학생의 정보, 원본 User-Agent.

**로그 줄**은 한 줄 JSON이고 `{"kind":"access","v":1,`로 시작한다. 필드는 순서까지 고정이다.

| 필드 | 값 |
|---|---|
| `kind`, `v` | `access`, `1` |
| `ts` | UTC ISO-8601(밀리초) |
| `service` | `ssumcp` \| `ssuagent` |
| `type` | `request` \| `tool` \| `login` \| `session` \| `logout` \| `chat` |
| `channel` | `web` \| `mcp` |
| `user` | `u:<16 hex>`(가명) \| `anon` |
| `session` | `s:<16 hex>`(묶음용 가명) \| `none` |
| `client` | 웹: `browser` \| `other` \| `unknown`. MCP(도구·`connect`·`disconnect`): 클라이언트가 initialize에서 보낸 `clientInfo.name`을 소문자로 바꾸고 `[a-z0-9._/-]` 밖의 문자는 `_`로, 32자에서 자른 값(예 `playmcp`, `mcp-gateway`, `anthropic/claudeai`). 없으면 `unknown`. 메트릭 태그는 이 값이 아니라 닫힌 집합(ADR 0104)이다 |
| `provider` | `saint` \| `lms` \| `library` \| `none` |
| `action` | 도구 이름, `METHOD /경로/{템플릿}`(일치 없음은 `UNMATCHED`), `login`, `create`·`connect`·`disconnect`, `logout`·`unlink`. 96자 이하 |
| `outcome` | `ok` \| `refused` \| `error` |
| `status` | HTTP 상태 또는 도구 envelope 상태(ADR 0104). `[A-Z0-9_]` 32자 이하 |
| `duration_ms` | 0 이상 정수 |
| `ip_prefix` | IPv4 `/24`, IPv6 `/48`, `none` |
| `geo_country` | ISO 국가 코드 \| `none` |
| `geo_city` | 도시 이름(영문, 64자 이하) \| `none` |
| `geo_lat`, `geo_lon` | 도시 중심 좌표(소수 둘째 자리) \| `null` |
| `net_org` | 통신사(ASN 조직명, 96자 이하) \| `none` |
| `via` | `direct`(브라우저) \| `server`(브라우저 아닌 클라이언트) \| `proxy`(호스팅 플랫폼 경유) \| `internal`(사내 Docker 망) |
| `ua` | 브라우저는 `<종류> <주버전> <OS>`. 그 밖은 알려진 클라이언트 이름(`python-httpx`, `node`, `curl`, `claude-user`, `openai-mcp` 등 닫힌 목록)과 1~3자리 주버전. 목록에 없으면 `other` |
| `rid` | 요청 ID(UUID 또는 32자리 hex) \| `none` |

**DB 행**(`access_events`)은 같은 값에 `student_id`, `name`, `major`를 더한다. 가명 열 이름은 `user_ref`다(`USER`는 SQL 예약어).
원시 IP 열은 없다.

- **신원**
  - 웹 요청은 JWT의 학번이다. MCP 요청은 로그인 때 `mcp_sessions.student_id`에 적은 학번을 1분 캐시로 읽는다.
  - `student_id`는 SmartID가 확인한 u-SAINT·LMS 로그인만 정한다. 도서관 로그인 ID(사용자가 입력)는 신원을 바꾸지 않는다.
  - 로그인하지 않은 웹 요청의 `session`은 `ip_prefix`·UA 요약·날짜로 만든다. 전체 IP로 만들지 않는다.
  - 이름과 학과는 DB 기록기가 로그인 프로필, `students`, 그 학번의 최근 기록 순으로 채운다.
  - `user`는 ssuAgent 사용량 원장과 같은 가명이다(HMAC-SHA256, 공유 키 `SSUAI_USAGE_HMAC_KEY`·`_FILE` = ssuAgent `USAGE_HMAC_KEY`).
    키가 없으면 줄의 `user`는 모두 `anon`이다.
- **위치**
  - IP는 요청 횟수 제한과 같은 `ClientIpResolver`(신뢰 proxy 수 기준)로 정한다. 위조한 `X-Forwarded-For` 앞부분은 믿지 않는다.
  - 앱이 로컬 DB-IP Lite 파일(CC BY 4.0, 「IP Geolocation by DB-IP」)로 국가·도시·통신사를 찾고 원시 IP는 버린다.
- **안전장치**: 모든 값은 닫힌 집합이거나 길이·문자가 제한된다. Jackson이 직렬화하므로 헤더로 줄이나 필드를 위조할 수 없다.
  줄에 학번, 이름, 학과, 원시 IP가 없다는 것을 테스트로 고정한다.
- **기록은 요청을 막지 않는다**: DB 기록은 크기 제한 큐와 batch insert이고, 넘치거나 실패하면 버리고
  `access_events_dropped_total{reason}`으로 센다.

운영자 조회(서버에서 `psql`):

```sql
-- 날짜별·월별 이용자
SELECT * FROM access_daily_actives WHERE kst_day >= current_date - 30 ORDER BY kst_day DESC;
SELECT * FROM access_monthly_actives ORDER BY kst_month DESC;
-- 그 시간에 누가 접속했나
SELECT ts AT TIME ZONE 'Asia/Seoul' AS kst, student_id, name, type, action, client, geo_city, net_org
FROM access_events WHERE ts >= '2026-12-01 09:00+09' AND ts < '2026-12-01 10:00+09' ORDER BY ts;
-- 한 사람이 한 일(학번 또는 Grafana에서 본 ref)
SELECT ts AT TIME ZONE 'Asia/Seoul' AS kst, type, action, outcome, client, geo_city
FROM access_events WHERE user_ref = 'u:0123456789abcdef' ORDER BY ts DESC LIMIT 200;
-- 사람 목록
SELECT * FROM access_people ORDER BY last_seen DESC;
```

ssuAgent의 `agent_access_events`와 함께 볼 때는 같은 이름의 열을 골라 `UNION ALL` 한다.

**한 사람의 삭제 요청**(처리방침의 삭제 요구). 서버에서 `psql`로 실행한다. 그 학번의 접속 기록만 지우고 다른 테이블은 건드리지 않는다.

```sql
BEGIN;
SELECT count(*) FROM access_events WHERE student_id = '<학번>';   -- 지울 행 수 확인
DELETE FROM access_events WHERE student_id = '<학번>';
COMMIT;
```

- 같은 날 ssuAgent 컨테이너에서 `python -m ssu_agent.usage forget <학번> --apply`로 채팅 쪽 기록도 지운다(`--apply` 없이 실행하면 개수만 센다).
- Grafana Cloud(Loki)의 가명 줄은 지울 수 없지만 14일 뒤 자동으로 사라진다. 그 줄에는 학번·이름·학과·원시 IP가 없다.
- 익명 일별 집계(`access_anon_daily`)에는 개인 항목이 없다.
- 그 사람의 MCP 세션이 아직 살아 있으면, 세션이 끝날 때까지 새 기록이 생길 수 있다. 로그아웃하거나 세션이 만료되면 멈춘다.

### 실용적인 구현 방법

- **파라미터화된 로깅** (`log.info("user {} fetched {} items", userId, count)`)을 사용한다. 문자열 연결은 의도치 않은 객체가 슬그머니 들어갈 수 있다.
- 민감한 DTO 필드에 커스텀 `@SensitiveField` 어노테이션을 붙이고, Logback·Jackson 마스커를 연결해 직렬화된 출력에서 `***`로 표시한다.
- 인증된 학교 응답에는 본문 대신 체크섬과 크기만 로깅한다.
- 테스트 픽스처에서는 **커밋 전에 개인 정보를 제거한다**. 실제 세션에서 캡처한 경우 `library-search-success.html`에 실제 학생 이름이 포함되어서는 안 된다.

---

## 5. 학교 자격증명 (LMS·u-SAINT)

이 규칙은 구현된 SAINT, LMS, 도서관 프로바이더 연동과 향후 추가될 프로바이더에 적용된다.

### 저장

- 학교 비밀번호를 평문으로 **절대** 저장하지 않는다. 비밀번호를 저장해야 한다면 `SSUAI_CREDENTIAL_ENCRYPTION_KEY`로 AES-GCM 암호화한다. 키는 환경 변수(또는 시크릿 매니저)에 존재하며, 절대 데이터베이스에 저장하지 않는다.
- 학교 시스템이 장기 세션을 허용하는 경우, 비밀번호보다 **세션 쿠키**를 저장하는 것을 선호한다 — 서버 측에서 무효화할 수 있는 쿠키는 재사용 가능한 비밀번호보다 피해 범위가 작다.
- 쿠키와 세션 토큰도 같은 키로 저장 시 암호화한다. 도서관 `Pyxis-Auth-Token`은 `LibrarySessionStore`에서 AES-GCM으로 암호화해 보관하며, 현재 `application.yml`의 도서관 세션 TTL은 7일이다.
- 도서관 웹 로그인 키는 서블릿 세션 id가 아니라 서버가 로그인 시 발급한 `ssuai_library_session` HttpOnly 쿠키다. 쿠키 `maxAge`는 `LibrarySessionStore` TTL과 맞춘다(ADR 0096).
- 저장된 자격증명은 소유 ssuAI 사용자에게 범위가 한정된다. 암호화 키는 환경별로 동일할 수 있지만, **레코드별 IV**는 반드시 유일해야 한다.

### LMS Canvas 웹 세션 (ADR 0106)

- **보관하는 것:** LMS 로그인 때 학생의 **Canvas 웹 세션**(`_normandy_session` 등)을 함께 받아 LMS 세션 jar에
  AES-GCM으로 저장한다. 학생이 브라우저에서 Canvas에 로그인한 것과 같은 권한이다.
- **왜:** 학교가 과제·공지·강의계획서에 대해 이보다 좁은 자격 증명을 주지 않는다.
- **어디에 쓰는가:** 과제·공지·강의계획서 도구의 Canvas REST GET(`/api/v1/`, `LmsHttpSession.getCanvasJson`)이다.
  - 쿠키 범위 규칙상 Canvas 호스트로 가는 다른 요청에도 함께 실린다: LearningX API GET, Canvas origin의
    다운로드·HEAD, 신뢰 origin 안의 redirect hop.
  - 이 서버가 보내는 LMS 요청은 GET·HEAD뿐이다. 쓰기 요청은 로그인 때의 `/login/canvas` POST 하나다.
- **얼마나 사는가:**
  - 로그인 때 jar에 Canvas 세션 기한(LearningX 토큰의 `exp`, 약 2시간)을 기록한다.
  - Canvas 세션 쿠키는 나중에 Canvas가 다시 줘도 이 기한을 넘지 못한다. 그래서 기한 뒤에는 어떤 요청에도
    실리지 않는다.
  - 확립되지 않은 로그인의 Canvas 쿠키는 저장하지 않는다.
  - 로그아웃·연결 해제 때 jar와 함께 지운다.
  - Canvas 서버 쪽 세션은 Canvas가 만료시킨다.
- **Canvas 로그인용 비밀번호:** 로그인 중 학교의 from_cc 페이지가 브라우저에 넘기는 Canvas 로그인용
  비밀번호(RSA로 암호화되어 실림)를 서버가 페이지 대신 한 번 복호화해 `/login/canvas`에 보낸다.
  - 학생의 SmartID 비밀번호가 아니다.
  - 바이트 배열로만 다루고 사용 뒤 지운다.
  - 로그·예외·저장소 어디에도 남기지 않는다.
  - 검증을 통과한 Canvas origin의 `/login/canvas`에만 보낸다.
- **끄기:** `SSUAI_LMS_CANVAS_SESSION_ENABLED=false`면 이 단계를 하지 않는다. 기존 LearningX 로그인만 한다.

### 도서관 좌석 샘플러 service session

- 좌석 시계열 샘플러는 사용자 로그인 여부와 무관하게 운영 데이터를 쌓아야 하므로, 사용자 도서관 세션을 재사용하지 않고 sampler 전용 service session을 사용한다.
- 프로덕션 자격증명은 서버의 root 전용 Compose 환경 파일에서 환경변수로만 주입한다(2026-10-15까지는 k8s Secret `ssuai-library-sampler`). env var 이름은 `SSUAI_LIBRARY_SAMPLER_LOGIN_ID`, `SSUAI_LIBRARY_SAMPLER_PASSWORD`다. 실제 값은 git, 문서, 로그에 남기지 않는다.
- `SSUAI_LIBRARY_SAMPLER_PASSWORD`는 일반 도서관 비밀번호다. backend는 Pyxis login 호출 직전에 oasis 웹 클라이언트와 같은 PBKDF2(SHA-1, 5000회) + AES-CBC 방식으로 암호화하고, 기존 `LibraryCredentialLoginService`로 `/pyxis-api/api/login`을 호출한다. 이 암호화는 upstream 호환용 인코딩이지 저장 암호화가 아니다.
- 로그인 결과 Pyxis token은 `LibrarySessionStore`에 `internal:seat-sampler` key로 저장된다. 값은 기존 도서관 세션과 동일하게 `SSUAI_CREDENTIAL_ENCRYPTION_KEY` 기반 AES-GCM으로 DB에 저장된다.
- `internal:seat-sampler`는 내부 상수이며 MCP 도구 입력, MCP auth link, HTTP session path에서 생성되거나 전달되지 않는다. 사용자 도구는 계속 사용자의 opaque library session key만 조회한다.
- 로그에는 Secret 값, raw password, AES-CBC ciphertext, Pyxis token을 남기지 않는다. 필요한 경우 `LibrarySessionStore.fingerprint(...)` 형식의 8자리 fingerprint만 사용한다.
- 환경 변수는 컨테이너 시작 시 반영되므로 값을 교체하면 백엔드 컨테이너를 다시 만들어(`docker compose up -d --no-deps <service>`) 새 값을 읽혀야 한다([deploy/README.md](../deploy/README.md) 6절).

### 조회

- 자격증명이 필요한 커넥터 내부에서만, 그리고 외부 호출 기간 동안만 복호화한다.
- DEBUG 레벨이라도 복호화 결과를 로깅하지 않는다.
- 기능 출시 첫날부터 "내 학교 자격증명 삭제" 엔드포인트를 제공한다. 사용자는 언제든 연동을 해제할 수 있어야 한다.

### 교체 및 유실

- 절차를 문서화한다: `SSUAI_CREDENTIAL_ENCRYPTION_KEY` 교체 → 저장된 자격증명 전체 재암호화 → 캐시된 세션 무효화.
- 키 유출이 의심되면 즉시 인시던트로 취급한다: 즉시 교체, 저장된 자격증명 전부 무효화, 사용자에게 학교 계정 재연동 요청.

### 하지 말아야 할 것

- "편의를 위해" 사용자의 학교 로그인을 ssuAI를 통해 프록시하지 않는다 — 매 로그인은 비밀번호를 처리하는 것을 의미한다. 공식 인증 흐름(OAuth 유사, SSO, IP 바인딩 등)이 있다면, 더 많은 작업이 필요하더라도 그것을 사용한다.
- "데모 목적"으로 ssuAI 사용자 여러 명이 하나의 학교 계정을 공유하지 않는다. 데모는 mock 커넥터로 실행한다.

---

## 6. 사용자 동의 및 action 확인

서버는 조회 도구와 더불어 **학교 상태를 변경하는 action 도구도 출시했다** — 도서관 좌석 예약·이석·반납(`prepare_reserve_library_seat`·`prepare_swap_library_seat`·`prepare_cancel_library_seat` + `confirm_action`), 비동기 대기 예약(`wait_for_library_seat`), LMS 자료 내보내기(`prepare_lms_material_export` + `confirm_lms_material_export`)가 그것이다. 이 섹션은 그 action 도구들이 따르는 필수 게이트를 정의하며, 아래 규칙은 모두 코드로 강제된다. 최초 적용 흐름은 도서관 좌석 자동 예약이다 ([ssuAI vision](https://github.com/ghdtjdwn/ssuAI/blob/main/docs/vision.md) 참조) — `confirm_action` 실계정 예약 E2E는 운영에서 검증되었다.

### 읽기 접근에 대한 동의

- ssuAI가 처음으로 사용자를 대신해 학교 시스템에 접근할 때(LMS 동기화, u-SAINT 동기화), 사용자는 명시적 동의 화면을 봐야 한다. 화면에는 *무슨* 데이터가 조회되는지, *왜* 조회하는지, *어떻게 해제하는지*가 명시되어야 한다.
- 동의는 타임스탬프·범위와 함께 기록되며, 설정 페이지에서 취소할 수 있다.

### action에 대한 확인

학교 상태를 변경하는 도구(`prepare_*` + `confirm_action`, LMS 자료 내보내기, 향후 u-SAINT write)는 반드시:

1. **드라이런**을 먼저 보여준다: "도서관 3층 217번 좌석을 14:00–17:00으로 예약하겠습니다. 확인하시겠습니까?"
2. 명시적인 사용자 "확인" 입력을 요구한다 — 자동 확인이나 기본값 예스는 안 된다.
3. 실행 **전에** 감사 로그 행을 기록하고(요청 페이로드, 사용자 ID, 타임스탬프), 실행 **후에** 또 기록한다(결과, 오류 발생 시).
4. 최종 결과를 명확하게 노출한다: 성공, 부분 성공, 또는 실패. 오류를 조용히 삼키지 않는다.

### 감사 로그

action 도구는 공유 `action_audit` 테이블로 감사한다(출시 완료). 전체 스키마, `PREPARED → EXECUTING → SUCCESS/FAILURE_*` 상태 머신, `prepare_X` + `confirm_action` MCP 형태는 [ADR 0015](adr/0015-action-tool-infrastructure.md)에 고정되어 있다. 이 문서가 보안 기준 문서로 남을 수 있도록 간략하게 요약하면:

- action당 하나의 행이 `PENDING → EXECUTING →` 종료 상태까지 원위치에서 변경된다. `dry_run_preview`는 사용자에게 보여준 정확한 텍스트를 기록한다.
- **stale action·owner isolation(ADR 0086·0098)**: MCP library prepare는 같은 `(MCP session owner, action type, target key)`의 직전 PENDING만 `SUPERSEDED`(종결·실행 불가)로 전이한다. 다른 대상의 action은 공존할 수 있으므로 `confirm_action`은 여러 건일 때 추측하지 않고 `ACTION_CONFLICT`와 명시 `action_id`를 요구한다. claim은 정확한 MCP session owner·PENDING·TTL을 row lock 아래 재검증하므로 foreign/stale action이 실행되지 않는다. legacy web/LMS 경로의 owner-wide supersede는 action-id targeting 부재를 위한 별도 호환 규칙이다.
- **소유권·명시 ID 강제(ADR 0055)**: `confirm_action`은 선택적 `action_id`를 받는다. 지정 시 `id AND student_id AND status=PENDING` WHERE 절 행 락으로 **해당 액션만** 확정하고, 타 owner·미존재·이미 처리/만료는 거부하며 다른 액션으로 폴백하지 않는다. 생략 시 활성 PENDING이 0건이면 안내, 다수면 거부(action_id 요구), 1건이면 그 액션을 ID로 확정한다.
- DB 권한에 의해 추가 전용 — 애플리케이션 사용자는 이 테이블에 `DELETE` 권한이 없다. 사용자는 API로 자신의 행만 읽을 수 있고, API를 통해 삭제하는 사람은 없다.
- 입력 페이로드의 민감 필드는 쓰기 시점에 마스킹된다 (§4 로깅이 요구하는 것과 동일한 `@SensitiveField` 메커니즘). 쿠키, 토큰, 학교 비밀번호, upstream HTML은 행에 포함되지 않는다.

---

## 7. 인증 및 세션

현재 웹 인증 흐름:

- **JWT를 불투명 세션 대신 선택.** 이 문서의 초안에서는 취소 가능성 때문에 불투명 Redis 기반 세션을 선호했지만, Task 14의 u-SAINT SSO 흐름이 Redis 도입 전에 출시해야 했고, ssuAI는 재사용 가능한 학교 비밀번호를 저장하지 않는다 (즉시 폐기하는 일회용 SmartID 토큰만 수신). 따라서 탈취된 access JWT의 피해 범위는 15분 TTL로 제한되어 있어, 대부분의 격차가 해소된다. refresh JWT는 로그아웃 시 `jti` denylist에 올리지만, refresh 재사용 차단은 cross-site rotation 장애를 만든 실제 원인이라 제거했다.
- **토큰 형태** — `JwtProvider`는 HS256 access JWT (15분 TTL)와 refresh JWT (14일 TTL)를 발급한다. 시크릿은 `SSUAI_JWT_SECRET` (32바이트 이상)에서 가져온다. 값이 비어 있으면 dev/test 편의를 위해 임시 랜덤 시크릿으로 폴백하므로, prod에서도 재시작 시 기존 토큰이 전부 무효화된다. `src/main/java/com/ssuai/global/auth/` 참조.
- **클라이언트에서 토큰이 존재하는 곳** — refresh JWT는 `HttpOnly`, `Secure`, `Path=/api/auth` 쿠키. SSO 콜백은 이 쿠키를 직접 싣지 않고, same-origin `POST /api/auth/exchange` 또는 `/api/auth/refresh`의 200 응답만 쿠키를 내려준다(ADR 0095). Access JWT는 프론트엔드 메모리에만 존재 (localStorage·sessionStorage 절대 안 됨). 모바일은 동일한 엔드포인트에 동일한 `Authorization: Bearer` 형태를 사용한다.

  | 환경 | `SameSite` | 이유 |
  |------|------------|------|
  | dev/test (`localhost:3000` ↔ `localhost:8080`) | `Lax` | 퍼블릭 서픽스 규칙 하에서 동일 사이트; Lax는 개발 도구에서 크로스 사이트 유출을 방지한다. |
  | prod (`ssuai.vercel.app` ↔ `ssumcp.duckdns.org`) | `None` | 등록 가능한 도메인이 다름 → 크로스 사이트. `/api/auth/refresh`에서 쿠키가 흐르려면 `None`이 필수; `Secure`는 `None`의 요구사항. |

  오버라이드는 `application-prod.yml`에 있다 (`ssuai.auth.refresh-cookie.same-site: None`). 전체 크로스 사이트 쿠키 인증 설계는 ADR 0014 Addendum과 ADR 0095를 참조.
- **ssuAI 측 비밀번호 없음.** ssuAI는 사용자가 선택한 비밀번호를 저장하지 않는다. u-SAINT·LMS 로그인은 SmartID가 자체 로그인 페이지에서 사용자의 학교 비밀번호를 처리한다. 예외는 도서관 연결이다. 도서관에는 SSO가 없어 학번과 비밀번호를 우리 화면에서 받아 도서관 로그인에 한 번 쓰고 버리며, 저장하는 것은 암호화한 도서관 세션뿐이다. 우리는 SSO 콜백을 통해 일회용 `sToken`·`sIdno` 쿼리 파라미터만 받아, `SaintSsoService.authenticate` 내부에서 신원으로 교환하고 즉시 폐기한다. 롤링할 `BCryptPasswordEncoder`는 없다.
- **SSO 콜백 code exchange** — u-SAINT 콜백은 refresh 쿠키를 직접 발급하지 않는다. Redis 1회용 code를 발급하고 프론트가 same-origin `POST /api/auth/exchange`로 교환하면, 그 순수 200 응답에서 access JWT와 refresh 쿠키를 받는다(ADR 0095).
- **로그인을 시작한 브라우저 확인** — 웹 u-SAINT 로그인은 브라우저가 만든 nonce의 SHA-256을 `state`로 SmartID에 실어 보내고, `POST /api/auth/exchange`가 nonce를 받아 code에 묶인 `state`와 맞을 때만 세션을 낸다. 남이 끝낸 SmartID 로그인의 callback 주소로는 로그인되지 않는다(ADR 0112).
- **요청 횟수 제한** — `POST /api/library/login` 10/min, `POST /api/chat` 30/min(로그인 사용자 전용, 비로그인 요청은 401. 운영에서는 이 경로가 꺼져 있다, ADR 0111),
  `/mcp` 600/min을 신뢰한 proxy hop에서 해석한 client IP별로 제한한다. 카운터는 Redis에 두어 인스턴스가
  늘어도 공유되고, MCP in-flight 요청(listening GET 포함)은 인스턴스별 per-IP 16/global 160으로, 오래 열리는
  listening GET은 따로 per-IP 4로 추가 제한한다(초과 시 429+Retry-After). 한 IP가 여러 학생을 실어 나르는
  gateway(PlayMCP, Claude.ai connector)일 수 있어 per-IP는 한 출처가 pod를 독차지하는 것만 막고, 실제 상한은 global이다. 거부 로그는 `rule=rate|concurrency`로 어느 검사가 막았는지 남긴다(IP는 남기지 않는다).
- **Refresh rotation** — refresh JWT는 각 `/api/auth/refresh` 호출 시 새 토큰으로 교체된다. 다만 예전 refresh 토큰도 자체 만료 전까지 재사용 가능하다. cross-site 쿠키 교체가 안정적으로 반영되지 않는 상황에서 reuse-denylist가 정상 사용자를 401로 잠그는 장애를 만들었기 때문이다.
- **Refresh denylist (Redis 영속)** — `RefreshTokenDenylist`는 로그아웃 revocation에 사용한다.
  `/api/auth/refresh`는 JWT parse 직후 JTI denylist를 확인하므로 로그아웃 전에 복사된 cookie도 다시
  access token을 만들 수 없다. 정상 rotation은 이전 JTI를 폐기하지 않아 cross-site cookie 재전송
  호환성을 유지한다. `RedissonClient`가 연결된 dev/prod에서는 무효화된 JTI를 잔여 수명 TTL로 공유한다.
  저장값은 서명 token 원문이 아니다. Redis 오류는 전체 로그인을 막지 않도록 fail-open이며, 그 짧은
  revocation 공백은 token 자체 TTL로 제한한다.

### MCP 개인 도구 세션 레이어

ssuMCP는 학교 시스템(SAINT/LMS/도서관)별 독립 세션을 단일 `mcp_session_id`로 관리한다. 세션 계층:

```
사용자 → start_auth(provider) → loginUrl + mcp_session_id 발급
         ↓
  브라우저에서 학교 계정 로그인
         ↓
  콜백 /api/mcp/auth/{provider}/callback
         ↓
  McpAuthSession (Postgres 영속, 7d TTL)
    ├── mcp_session_id (opaque, UUID 기반)
    ├── userId (ssuAI 계정 외래키)
    └── 프로바이더별 링크
          ├── SAINT → sToken → McpAuthSession sub-row
          ├── LMS → LMS 쿠키 (AES-256-GCM 암호화)
          └── LIBRARY → Pyxis-Auth-Token (AES-256-GCM 암호화)
```

**개인 도구 호출 흐름:**

```
MCP tools/call { params: { mcp_session_id: "xxx" } }
    │
    ▼
McpAuthHelper.principalKey(mcp_session_id)
    └── McpAuthSessionStore.findBySessionId(mcp_session_id)
          → 없거나 만료 → AUTH_REQUIRED + loginUrl 반환 (에러 아님)
          → 있음 → sessionKey 추출 → 복호화 → upstream 호출
```

**보안 속성:**

- `mcp_session_id`는 로그에 기록하지 않는다. 로그에는 `McpAuthSessionId.fingerprint()` (SHA-256 앞 8자리 hex)만 사용.
- transport 비결속: 같은 `mcp_session_id`로 새 HTTP 연결을 맺어도 세션이 유지됨. SSE 재연결 시 세션 ID 재사용.
- `mcp_session_id`는 HTTP 헤더가 아닌 MCP 도구 파라미터로 전달. 도구 레이어에서만 유효.
- 세션 만료(`expires_at` 경과) → "session expired" 에러. 재인증 loginUrl 포함.

**ADR 참조:** ADR 0031 (McpWebSession), ADR 0036 (MCP auth opt-in two-mode), ADR 0037 (PRM authorization servers)

---

## 8. 전송 및 네트워크

- 인터넷에서 접근 가능한 모든 환경에서 HTTPS만 사용한다. 로컬 개발은 평문 HTTP를 사용할 수 있다.
- 프로덕션 응답에 HSTS 헤더를 포함한다.
- CORS allowlist는 공개 read/SSE endpoint에만 명시적으로 열린다(ADR 0087). prod exact origin은 `SSUAI_FRONTEND_ORIGIN`, preview는 `https://ssuai-*.vercel.app`, local은 `localhost:3000`/`127.0.0.1:3000`이다.
- 공개 CORS mapping은 `allowCredentials(false)`다. 직접 origin 호출은 학식·기숙사 식단, 공지, 시설, 학사일정, 도서관 좌석 상태/SSE, 도서 검색처럼 로그인 없는 GET/SSE만 허용한다. refresh cookie, library `ssuai_library_session`, SmartID/LMS Bearer, 예약/대출, MCP web session, agent stream은 ssuAI same-origin proxy path를 유지한다.
- 학교 시스템으로의 아웃바운드 연결은 학교 사이트가 지원하는 경우 HTTPS를 사용한다. 학교 엔드포인트가 HTTP 전용이라면 문서화하고 응답을 신뢰하지 않는 것으로 취급한다 (방어적으로 파싱한다).

---

## 9. 입력 검증 및 출력 처리

- 모든 요청 DTO는 Jakarta Bean Validation(`@NotBlank`, `@Size`, `@Pattern` 등)을 사용한다. Controller 레이어에서 이를 강제하며, 하위 레이어는 검증된 입력을 가정할 수 있다.
- 데이터베이스 접근은 JPA·파라미터화된 쿼리만 사용한다 — 문자열 연결 SQL은 절대 안 된다.
- 프론트엔드는 React의 기본 이스케이핑으로 사용자 제공 콘텐츠를 렌더링한다. `dangerouslySetInnerHTML` 사용은 PR에 명시적 보안 리뷰 코멘트가 필요하다.
- 아웃바운드 HTML 파싱 (Jsoup, Playwright)은 학교 HTML을 신뢰하지 않는 것으로 취급한다: 저장 전에 정제하고, 사용자에게 원시 HTML을 다시 렌더링하지 않는다.

---

## 10. 의존성 및 공급망

- Gradle과 npm/pnpm 의존성 버전을 고정하고, 락파일(`gradle.lockfile`, `pnpm-lock.yaml`)을 커밋한다.
- 의존성 취약점은 GitHub 취약점 알림으로 확인하고, 버전 갱신은 필요할 때 직접 한다.
- `./gradlew dependencyCheckAnalyze` (OWASP Dependency-Check) 또는 동등한 SCA 도구를 월별로, 그리고 모든 릴리즈 브랜치에서 실행한다.
- 헬퍼 함수 하나를 위해 의존성을 추가하지 않는다 — 공급망 위험이 그 값어치를 하지 않는다.

---

## 11. 크롤링 예절

ssuAI는 숭실대 자체 시스템을 크롤링한다. 정중하게 처리한다:

- 클라이언트를 정직하게 식별한다: 저장소 URL을 담은 `ConnectorUserAgent.VALUE`(`ssuMCP (+https://github.com/ghdtjdwn/ssuMCP)`)를 모든 real connector가 공통으로 보낸다.
- 공개 페이지의 `robots.txt`를 준수한다.
- 적극적으로 캐시한다 (`architecture.md` §7 참조) — 캐시 히트 하나가 학교 서버로의 요청 하나를 줄인다.
- 커넥터별로 아웃바운드 호출을 횟수 제한한다 (예: 학식 사이트에 최대 1 req/sec). 커넥터 안에 간단한 토큰 버킷으로 구현한다.
- `429` 또는 `503` 시 지수 백오프한다. 반복 요청하지 않는다.
- 사용자를 보호하기 위해 설계된 자동화 방지 수단(CAPTCHA, IP 바인딩)을 우회하지 않는다. 보호 장치가 있다면 멈추고 재고하라는 신호이지, 회피하라는 신호가 아니다.

---

## 12. 기능별 보안 체크리스트

새 기능을 머지하기 전에 작성자(및 리뷰어)가 확인:

- [ ] 이 기능이 **공개(Public)** 클래스보다 높은 데이터를 다루는가? 그렇다면 무엇인지 나열한다.
- [ ] 새로운 시크릿이 도입되는가? 그렇다면 환경 변수로 구동되고 `.env.example`에 있는가?
- [ ] 새로 로깅되는 것이 있는가? §4 "절대 로깅하지 말아야 하는 것"과 대조했는가?
- [ ] 학교 데이터 기능이라면: 명시적 사용자 동의가 있는가?
- [ ] action 기능이라면: 드라이런 + 확인 + 감사 로그가 있는가?
- [ ] Controller 경계에서 입력이 검증되는가?
- [ ] 테스트에 실제 개인 데이터가 없는가 (픽스처에 실제 학번·성적·쿠키 없음)?
- [ ] 의존성이 추가됐는가? 버전이 고정됐는가? 신뢰할 수 있는 관리자인가?

이 체크리스트는 프로젝트에 PR 템플릿이 생기면 복사해서 사용할 수 있도록 여기에 둔다.

---

## 13. 인시던트 대응 (경량)

실제 또는 의심되는 유출이 발생하면:

1. **피해 확산 차단.** 유출된 시크릿을 즉시 교체한다(`SSUAI_CREDENTIAL_ENCRYPTION_KEY`, DB 비밀번호, API 키 등).
2. **세션 무효화.** 사용자 세션이나 학교 쿠키가 영향을 받을 수 있다면, 영향받은 모든 사용자의 재로그인을 강제한다.
3. **히스토리에서 제거.** 커밋된 시크릿은 git 히스토리에 영구적으로 남는다 — 교체한다. 히스토리 단독 재작성은 시도하지 않는다.
4. **사용자에게 알림.** 개인 데이터나 학교 데이터가 노출됐을 수 있다면 사용자에게 알린다. PR보다 정직함이 우선이다.
5. **간단한 사후 분석 작성.** `docs/incidents/YYYY-MM-DD.md`에: 무슨 일이 있었는지, 어떻게 발견했는지, 무엇이 변경됐는지, 앞으로 다르게 할 것이 무엇인지. 사후 분석은 학습을 위한 것이지 비난을 위한 것이 아니다.

---

## 14. 현재 보안 상태

이 서버는 이제 연동된 프로바이더 세션과 민감한 학사 데이터를 처리한다. 따라서:

- 프로바이더 세션 자료는 시크릿이며 암호화되거나 임시적으로 유지되어야 한다. 로깅되거나 도구 응답을 통해 반환되어서는 안 된다.
- MCP private 도구는 해당 프로바이더가 연동될 때까지 `AUTH_REQUIRED`를 반환한다. 층별 집계만 반환하는 `get_library_seat_status`는 내부 sampler token을 쓰는 공개 read이며, 예약·추천·내 좌석·대출 같은 사용자별 도구는 계속 LIBRARY 연결을 요구한다.
- 채팅 턴에서 private 도구를 호출하면, 결과 합성과 이후 대화 히스토리는 공개 프로바이더 풀 대신 설정된 private LLM 프로바이더 정책을 사용한다.
- 도서관 층별 좌석 캐시는 `floor + upstream token 존재 여부`로 구분한다. 좌석 수는 전역 aggregate라 production의 내부 sampler와 사용자 token 호출은 authenticated category를 공유하되, token 원문·사용자 식별자·개인 좌석 정보는 캐시 값과 key에 포함하지 않는다.
- 학교 상태를 변경하는 action 도구(도서관 예약·이석·반납, LMS 자료 내보내기)는 출시되었으며, §6의 `prepare_*` + `confirm_action` 2단계 확인과 `action_audit` 감사 요구사항을 모두 강제한다.

---

## 14-1. 보안 하드닝 (2026-06 remediation)

> 여러 독립적인 보안 리뷰에서 모인 지적을, **코드 대조로 진짜/오진/이미고침을 가른 뒤** wave 단위로 반영한 결과다. 오진 판정·signoff 근거는 각 항목의 ADR에, 미해결 항목은 `docs/security-followups.md`에 정리했다. 아래는 **배포 완료된 제어(live control)**의 색인이며, 각 항목의 배경·대안·근거·동작 원리는 링크된 ADR에 있다(여기서 중복하지 않는다).

이 절은 색인이다. 같은 제어를 더 깊게 다루는 기존 절(§5 자격증명, §6 action 확인, §7 인증·세션, §8 전송)과 충돌하지 않으며, 거기서 빠진 "이번 remediation에서 새로 추가/강화된 제어"만 한 줄씩 요약·링크한다.

| 제어 | 무엇 + 왜 | 근거 |
|------|-----------|------|
| **SSO callback authorization-code 교환** | u-SAINT SSO 콜백은 더 이상 `Set-Cookie`를 싣지 않는다. Redis 1회용 code(TTL 120s, 단일 사용, fail-closed)를 URL로 전달하고, same-origin `POST /api/auth/exchange`의 비리다이렉트 200 응답만 refresh 쿠키를 발급한다. 프론트/인그레스/CDN의 다중 `Set-Cookie` 파싱·redirect 처리 차이에 로그인 성공 여부를 걸지 않는다. | [ADR 0095](adr/0095-sso-authorization-code-exchange.md) |
| **도서관 세션 영구 쿠키 키** | 도서관 `LibrarySessionStore` 키를 Tomcat 인메모리 세션 id에서 서버 발급 UUID 쿠키(`ssuai_library_session`)로 교체했다. 쿠키는 HttpOnly, prod Secure/SameSite=None, maxAge=저장소 TTL이며 모든 소비 경로는 `LibrarySessionKeyResolver`를 통한다. 롤링 재배포·파드 전환 때 키가 증발해 401이 나는 문제를 제거한다. | [ADR 0096](adr/0096-library-session-persistent-cookie.md) |
| **명시 세션 우선 + OAuth-sub 소유권 가드** | 일반 private 도구는 `McpSessionResolver`에서 명시 `mcp_session_id`를 정확히 검증하고, 유효 transport binding과 다르면 `SESSION_MISMATCH`로 종료한다. 명시 ID가 없을 때만 transport binding을 사용한다. 인증 콜백의 `bindOrVerifyOauthSubject`는 기존 oauth-sub를 덮어쓰는 세션 고정/권한 상승을 막고, OAuth state는 JPQL `deleteIfActive` 행수 claim으로 1회만 소비한다. 거부 응답은 세션 ID·login URL·데이터를 반환하지 않는다. | [ADR 0098](adr/0098-authoritative-mcp-session-resolution.md), [ADR 0056](adr/0056-mcp-oauth-ownership-guard-state-consume.md) |
| **CSRF Origin/Referer 가드** | `CsrfOriginGuardFilter`가 `/api/*` 상태변경(POST/PUT/PATCH/DELETE)에서 Origin(없으면 Referer) origin이 `ssuai.frontend.origin` allowlist와 불일치하면 403. **Origin·Referer 둘 다 없으면 허용**(비브라우저 호출 = CSRF 불가). `/api/mcp/auth/**`(SSO 콜백)·`/mcp`(Bearer)·actuator는 제외. SameSite는 **None을 유지**한다 — prod 프론트(vercel.app)↔백엔드(duckdns.org)가 cross-site라 refresh 쿠키가 cross-site로 흘러야 하고, Lax로 바꾸면 auth refresh가 깨진다(외부 리뷰의 "Lax 전환" 처방은 오진으로 거부). | [ADR 0057](adr/0057-csrf-origin-referer-guard.md) |
| **prod 설정 fail-fast** | `ProdConfigValidator`가 DB·JWT·암호화 키·OAuth·LLM 키뿐 아니라 모든 connector mode를 검증한다. blank/mock은 명시적 비상 데모 override가 없으면 startup 실패한다. | [ADR 0058](adr/0058-prod-config-fail-fast.md), [ADR 0100](adr/0100-production-security-boundaries.md) |
| **예약 audit SoT + crash reconciliation** | 예약 worker가 intent와 audit을 함께 끝내고, MCP cancel/swap claim·종료는 독립 transaction으로 내구화한다. 프로세스 중단이나 write 응답 유실로 남은 `EXECUTING`은 오류와 권위 있는 no-record를 구분한 current-charge 관찰 뒤 성공·안전한 재실행·원좌석 보상·부분 실패 중 하나로 수렴한다. | [ADR 0059](adr/0059-reservation-audit-single-source-of-truth.md), [ADR 0099](adr/0099-crash-reconciled-library-actions.md) |
| **`/api/chat` read-only / HITL 경계** | `LlmChatService`의 챗 LLM에서 쓰기/confirm 도구 9종 + auth 4종 + LMS 본문 6종(`read_lms_material` + ADR 0105 과제·공지·강의계획서 5종, 총 19종)을 도구 discovery에서 제외 + `executeToolCall`에서 방어적 거부(defense-in-depth). 챗 엔드포인트엔 HITL 확인 단계가 없으므로 write 실행은 ssuAgent HITL(`/agent` graph interrupt → confirm) 경로에만 속하게 고정. 챗 LLM이 prepare+confirm을 한 배치로 emit해 사람 확인 없이 예약/export하는 우회 제거. | [ADR 0060](adr/0060-chat-read-only-hitl-boundary.md) |
| **공유 rate limit + 입력 길이·동시성 상한** | REST 위험 경로와 익명 `/mcp` POST·GET SSE를 신뢰 proxy hop 기반 IP로 제한한다. window 예산은 Redis 공유, Redis 장애 시 인스턴스 로컬 fallback이며 async stream 완료까지 MCP servlet/connection 점유를 인스턴스 로컬 per-IP/global cap으로 제한한다. | [ADR 0061](adr/0061-per-ip-rate-limit-input-caps.md), [ADR 0080](adr/0080-multipod-shared-ratelimit-dualcap.md), [ADR 0100](adr/0100-production-security-boundaries.md) |
| **공급망 재현성 (+ k3s 시절 pod-security)** | GitHub Actions를 40자 commit SHA로 핀(태그 재지정 공격 무력화), Gradle wrapper jar sha256 검증, Docker base image `@sha256:` digest 핀 — 현재도 유효. k3s 시절(~2026-10-15)에는 pod에 `seccompProfile:RuntimeDefault` + `automountServiceAccountToken:false` + 권한상승 차단/capabilities drop, read-only rootfs(`/tmp` emptyDir + JVM/JNA tmpdir 고정)를 적용했고 NetworkPolicy는 미적용이었다(`docs/security-followups.md` R1). 현재 Compose에서는 DB·Redis·Kafka를 호스트 포트 없는 internal 네트워크에 두고 Actuator 포트를 프록시하지 않는다(ADR 0101). | [ADR 0062](adr/0062-supply-chain-k8s-pod-security.md), [ADR 0066](adr/0066-readonly-rootfs.md) |

같은 remediation에서 함께 들어간, 별도 ADR이 없는 제어(상세는 위 §):

- **LMS export 하드닝** — 다운로드 path-traversal canonical 검증(toRealPath + 컴포넌트 startsWith, fail-closed 404), `BoundedOutputStream` 파일당 바이트 상한(`ssuai.lms.export.max-bytes-per-file`, mid-flight 차단), 내부 예외 비노출, 다운로드 응답 no-referrer/no-store/no-cache. ZIP 스트림은 DB의 READY→DOWNLOADED 조건부 UPDATE를 먼저 선점한 요청 한 건에만 제공하며, 전송 중 연결이 끊겨도 capability는 소비 상태를 유지한다([ADR 0067](adr/0067-lms-single-use-download-token.md)).
- **SSE intent IDOR 차단** — 예약 intent SSE(wait/events)에서 `intent.sessionKey == caller` 검증, 불일치 404(타인 intent 진행상황 누수 차단) + SSE registry per-intent 상한·빈키 정리. 도서관 로그인 키는 이후 ADR 0096의 서버 발급 영구 쿠키로 이동했다.
- **Refresh logout denylist Redis 영속(P1-Q)** — §7 참조. 로그아웃된 refresh `jti`를 Redis에 잔여 수명 TTL로 저장(JVM 재시작·다중 인스턴스 재사용 차단), Redis blip 시 fail-open.
- **PBKDF2 키 1회 캐싱(M②)** — `LibraryPasswordEncryptor`가 매 호출 PBKDF2를 돌리던 것을 `SecretKeySpec` 1회 캐싱으로 전환(CPU 소진 DoS 완화).
- **간접 프롬프트 인젝션 가드(#25)** — 도구 출력을 untrusted로 취급하는 정책 + `[TOOL_RESULT]` 델리미터를 `callLlm` 단일 지점에 적용.
- **운영 endpoint 격리** — `/v3/api-docs`와 Swagger는 prod에서 끄고, Actuator는 앞단 Caddy가
  프록시하지 않는 management port 8081로 분리한다. 컨테이너 healthcheck만 이 포트를 사용하며 공개
  주소의 `/actuator/*`는 404다.
- **채팅 사용자간 격리(#1)** — §14 참조. 인메모리 채팅 store를 `(owner, conversationId)` 복합키로 전환 + conversationId를 서버 발급 128bit로(크로스오너 lookup 빈결과 → 누출 차단).

---

## 15. 남은 보안 결정

> 아래 항목 중 횟수 제한·감사 페이로드 결정은 2026-06 보안 remediation에서 **완료**됐다(상세·근거는 §14-1 색인과 링크된 ADR). 미해결 항목은 `docs/security-followups.md`에서 단일 관리하므로 여기서 중복하지 않는다.

- **(완료) 횟수 제한 + 모니터링** — 로그인·chat·confirm·refresh·MCP에 공유 IP budget과
  Retry-After를 적용한다([ADR 0061](adr/0061-per-ip-rate-limit-input-caps.md), [ADR 0100](adr/0100-production-security-boundaries.md)).
  Prometheus/Grafana 모니터링은 2026-10-15 이관 뒤 운영하지 않는다([ADR 0101](adr/0101-single-vm-docker-compose-timer-pull.md)).
- **(완료) action 감사 페이로드 저장 + 마스킹** — 예약·이석·반납·LMS export action이 모두 `action_audit` 테이블로 감사된다(출시 완료, §6·[ADR 0015](adr/0015-action-tool-infrastructure.md)). 저장 페이로드는 좌석·도서·term/콘텐츠 식별자 등 비민감 입력만 담으며, 쿠키·토큰·학교 비밀번호·upstream HTML은 §6 정책상 감사 행에 포함하지 않는다. 예약 audit 단일 진실원천(fail-closed)은 [ADR 0059](adr/0059-reservation-audit-single-source-of-truth.md).
- **(완료) 멀티 인스턴스 세션 스토어·워커 동시성** — k3s 시절 backend replicas=2/HPA 2~3에 맞춰 outbox/export worker는 `FOR UPDATE SKIP LOCKED` claim/lease를 사용하고, inbound/Pyxis rate limit은 Redis 분산 카운터를 사용한다. 세션·action·intent의 내구성 source of truth는 PostgreSQL이며 세부 근거는 [ADR 0079](adr/0079-multipod-background-row-claim-lease.md), [ADR 0080](adr/0080-multipod-shared-ratelimit-dualcap.md), [ADR 0088](adr/0088-ha-replicas-hpa-pdb.md)에 기록한다.
---

## 16. MCP 세션 인증 — 2-mode 아키텍처 (ADR 0036)

> 상세 설계 결정 근거: `docs/adr/0036-mcp-auth-optin-two-mode.md`

### 왜 2가지 모드가 필요한가

외부 MCP 클라이언트(예: ChatGPT)는 LLM 응답의 인자(argument)로 `mcp_session_id`를 유지해야 한다. ChatGPT는 턴 경계에서 이 값을 드랍하는 경우가 있어, 매 호출마다 새 orphan 세션이 생성되고 로그인이 항상 필요한 **무한 AUTH_REQUIRED 루프**가 발생할 수 있다. 이를 해결하기 위해 두 가지 신원 운반 레이어를 선택적으로 사용한다.

### 기본 모드 (mcp_session_id 기반 + transport 바인딩)

모든 클라이언트의 기본 동작. 변경사항 없음:

1. `start_auth(provider)` 호출 → `mcp_session_id` 발급 + 브라우저 로그인 URL 반환.
2. 사용자가 브라우저에서 로그인 완료.
3. 이후 모든 private 도구 호출에 `mcp_session_id` 포함.

**Transport session binding(ChatGPT 루프 수정):** `start_auth` 실행 시, 서버는 현재 HTTP 연결의 `Mcp-Session-Id` 헤더(transport-layer 식별자)를 세션에 바인딩한다. 이후 LLM이 `mcp_session_id`를 드랍해도 transport ID가 안정적으로 유지되면 서버가 같은 세션을 찾을 수 있다. 이 바인딩은 **서버가 연결에 직접 귀속**시키므로 크로스-유저 하이재킹이 없다. (opaque ID 병합과의 차이: 클라이언트 제공 값을 신뢰하지 않음.)

### 옵트인 OAuth RS 모드 (rs-enabled=false 기본)

> `SSUAI_OAUTH_RS_ENABLED=true` + `SSUAI_OAUTH_ISSUER_URI` + `SSUAI_OAUTH_AUDIENCE` 설정 시 활성화.
> 기본값은 모두 비활성 — 기존 동작 완전 보존.

- MCP 클라이언트가 HTTP 계층에서 Bearer JWT를 전달하면, 서버는 이를 검증하고 `SecurityContextHolder`에서 `sub`(구글 사용자 고유 ID)를 읽는다.
- `sub`는 LLM 인자가 아닌 **HTTP 헤더에서 온다** → LLM이 드랍할 수 없음 → 세션이 대화를 넘어 안정적으로 유지됨.
- **학교 비밀번호 저장 없음:** OAuth 모드는 신원 고정만 한다. 학교 시스템(u-SAINT/LMS/도서관) 로그인은 여전히 브라우저 플로우 1회 필요. 세션 TTL 내에서는 재로그인 없이 동작("자동로그인" 효과). 학교 비밀번호는 이 모드에서도 저장하지 않는다.
- **기술 구현:** `spring-boot-starter-oauth2-resource-server` + 커스텀 `McpOAuthSecurityConfig`. `/mcp/**` 는 `permitAll()` — 토큰 없으면 anonymous 통과(원래 모드), 토큰 있으면 검증·SecurityContext 채움, 만료·무효면 401. audience 검증 강제 (`JwtClaimValidator<List<String>>`).
- **체인 스코프 (ADR 0074):** OAuth 리소스 서버 필터는 **두 SecurityFilterChain으로 분리**돼 있고, OAuth 체인은 `securityMatcher("/mcp","/mcp/**","/.well-known/**")`로 **MCP 표면에만 한정**된다(@Order(1)). 나머지 경로(REST·`/api/auth/**`·chat)는 permissive 2번 체인(@Order(2))이 받고 웹 세션 인증은 서블릿 `JwtAuthFilter`가 담당한다. 이유: `BearerTokenAuthenticationFilter`는 *인증* 필터라 `permitAll()`(인가 규칙)과 무관하게 Bearer가 보이면 무조건 Auth0 디코더로 검증한다 — 스코프 없는 단일 체인이면 prod(`rs-enabled=true`)에서 ssuAI 자체 HS256 웹 세션 JWT를 "Auth0 토큰 아님"으로 401시켜 u-SAINT 로그인 후 개인화 API 전체가 죽는다(2026-07-03 실제 prod 장애). 회귀 가드 = `McpOAuthChainScopingTests`(WireMock OIDC로 `rs-enabled=true` 부팅해 웹 JWT `/me` 200 · `/mcp` challenge 유지 · PRM `authorization_servers` 유지 동시 검증).
- **RFC 9728 PRM:** `/.well-known/oauth-protected-resource` 노출 → OAuth 클라이언트의 AS 자동 발견. ⚠️ Spring Security 7은 이 문서를 **자동 등록된 `OAuth2ProtectedResourceMetadataFilter`로 직접 서빙**한다(같은 경로의 수제 `@GetMapping`은 필터가 먼저 실행돼 가려짐). 기본 문서엔 외부 AS를 알 수 없어 `authorization_servers`가 빠지므로, `protectedResourceMetadata(...).protectedResourceMetadataCustomizer(...)`로 issuer를 주입해야 ChatGPT가 Auth0를 발견한다 (ADR 0037, 없으면 `start_auth` 무한 루프).
- **ChatGPT OAuth (Auth0 DCR) 운영 설정 (ADR 0038):** ChatGPT 커넥터는 DCR로 등록되는 **third-party 앱**이라 Auth0 쪽에 3가지가 필요하다 — ① API 식별자 = `https://ssumcp.duckdns.org/mcp`(= ChatGPT가 RFC 8707 `resource`로 보내는 커넥터 URL)이고 서버 `SSUAI_OAUTH_AUDIENCE`도 동일해야 토큰 `aud`가 검증을 통과 ② **default client grant**(`default_for:third_party_clients`)로 모든 DCR 클라이언트에 API 접근 허용(매 연결마다 새 client_id라 per-client grant는 무용) ③ 로그인 connection을 **domain connection**(`is_domain_connection:true`)으로 승격. 서버엔 Auth0 관리 자격증명 불필요(공개 JWKS로 JWT만 검증) — 위 설정은 Management API로 1회 수행. 상세: TROUBLESHOOTING 2026-06-18 "Auth0 DCR 5단 관문".

### 명시 ID 우선 세션 해석 (`McpSessionResolver`, ADR 0098)

일반 private tool은 nonblank `mcp_session_id`를 정확한 권한 경계로 취급한다. 해당 세션이 없거나
만료·무효면 `INVALID_SESSION`이고, 현재 OAuth/transport binding과 다르면 `SESSION_MISMATCH`다.
두 경우 모두 다른 세션으로 fallback하거나 session ID·login URL을 응답에 넣지 않는다.

명시 ID가 없을 때만 현재 `Mcp-Session-Id` binding을 사용하고 없으면 `NO_SESSION`이다. OAuth subject는
이 binding의 소유권을 검증할 뿐, 일반 작업에서 새 binding을 만들지 않는다. `start_auth`만 명시 rebind
컨텍스트에서 binding을 변경할 수 있다.

### 보안 불변 조건

| 조건 | 이유 |
|------|------|
| 학교 비밀번호(u-SAINT/LMS/도서관)는 저장하지 않는다 | OAuth 모드도 신원 고정만; 학교 자격증명 저장 없음 |
| 명시 ID는 exact match이며 transport보다 우선 | 잘못된 explicit ID가 현재 연결의 다른 개인 세션으로 fallback하지 않음 |
| `Mcp-Session-Id`와 OAuth sub는 생략 호출의 binding 소유권만 증명 | ordinary tool이 암묵적으로 rebind하지 않음 |
| RS 모드 비활성 시 JWT 검증 완전 OFF → oauth 클래스 자체 미생성 | `rs-enabled=false` 기본값의 의미 |

---

## 로그 금지 항목

| 항목 | 금지 패턴 | 허용 패턴 |
|------|----------|---------|
| `sessionKey` | `log.info("... sessionKey={}", sessionKey)` | `log.info("... sessionKey={}", LibrarySessionStore.fingerprint(sessionKey))` |
| `accessToken` / `token` | 값 직접 로그 | `LibrarySessionStore.fingerprint(token)` 또는 로그 생략 |
| `password` | 어떤 형태로도 금지 | - |
| `Authorization` 헤더값 | 직접 로그 금지 | - |
| 쿠키값 | 값 직접 로그 금지 | 쿠키 이름만 로그 허용 |

`LibrarySessionStore.fingerprint(value)`는 SHA-256 해시의 앞 8자 hex를 반환한다. 로그 상에서 같은 값을 추적할 수 있으면서, 원문을 복원할 수 없도록 만든 디버깅용 식별자다.
