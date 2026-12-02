# ADR 0106 — 로그인 때 Canvas 웹 세션을 함께 받는다

| 항목 | 내용 |
|---|---|
| 날짜 | 2026-12-02 |
| 상태 | Accepted |
| 범위 | `LmsSsoService`, `LmsCanvasWebLogin`, `ssuai.lms.canvas-session-enabled`·`gw-start-url`, `LmsHttpSession.getCanvasJson`, `LmsCourseworkService`의 Canvas 거절 처리, `lms.canvas.session` 메트릭 |
| 연관 ADR | [ADR 0105](0105-lms-coursework-read-and-listing-cache.md)(과제·공지·강의계획서 도구, M1), [ADR 0104](0104-usage-metrics-without-kafka.md)(메트릭), [ADR 0103](0103-lms-material-text-read.md) |

---

## 배경

ADR 0105의 다섯 도구는 Canvas REST(`/api/v1`)에서 과제·공지·강의계획서를 읽는다. 운영 확인(M1)
결과는 다음과 같았다.

- Canvas REST가 서버 세션에 401을 준다. 그래서 다섯 도구가 모두 `LMS_API_UNAVAILABLE`이다.
- 로그인 뒤 jar의 쿠키는 다음뿐이다: `WAF, XSRF-TOKEN, coursecatalog_session, laravel_session,
  laravel_token, xn_api_token, xn_coursecatalog_api_token`. Canvas 세션 쿠키는 없다.
- 즉 서버의 로그인은 LearningX에만 로그인하고 Canvas에는 로그인하지 않는다.

브라우저는 다르다. 실제 SmartID 토큰으로 재현해 확인한 흐름은 아래와 같다(2026-12-02).

1. `lms.ssu.ac.kr/xn-sso/gw.php?from=web_redirect&cvs_lgn=true`
   - 302를 주고 `xn_sso_uniqid_for_this_login`을 설정한다.
   - 이 호출이 이번 로그인 시도를 "Canvas 로그인"으로 표시한다.
2. `gw-cb.php`(sToken·sIdno를 쿠키로 보냄)
   - `https://lms.ssu.ac.kr/login/callback?result=…`로 302를 준다.
3. 그 callback 페이지
   - `var isCanvasLogin = true;`가 들어 있다.
   - `window.location.href = "https://canvas.ssu.ac.kr/learningx/login/from_cc?result=…"`가 들어 있다.
   - 1을 거치지 않으면 `isCanvasLogin = false`이고 from_cc를 iframe으로 연다. 지금까지 서버의 동작이다.
4. `from_cc` 페이지
   - `xn_api_token`·`laravel_session`을 설정한다.
   - Canvas 로그인 폼(`id="login_form"`, `POST https://canvas.ssu.ac.kr/login/canvas`)을 준다.
   - `window.loginCryption("<암호문>", "<한 줄 PEM RSA 개인키>")` 호출이 들어 있다. 페이지 스크립트가
     JSEncrypt(RSA PKCS#1 v1.5)로 암호문을 풀어 비밀번호 칸에 넣고 제출한다.
5. `POST /login/canvas`
   - `/?login_success=1`로 302를 준다.
   - `_normandy_session`, `_legacy_normandy_session`, `log_session_id`, `_csrf_token`을 설정한다.
   - 이후 같은 jar로 Canvas REST(`users/self`, `courses`, `announcements`, 강의계획서, 과제)가 200이다.
     같은 jar의 LearningX bearer도 그대로 200이다.

학교는 이 데이터에 대해 이보다 좁은 자격 증명(읽기 전용 토큰, OAuth 범위 등)을 주지 않는다.
소유자는 이 흐름을 구현하기로 결정했다.

---

## 결정

로그인 때 위 흐름을 서버가 그대로 따라가 Canvas 웹 세션을 받는다. 받은 세션은 기존 LMS 세션 jar에
함께 암호화해 저장하고, 과제·공지·강의계획서 도구의 Canvas REST GET에만 쓴다.

### 서버가 새로 보관하는 것

- **무엇:** Canvas 웹 세션 쿠키(`_normandy_session` 등)다. 학생이 브라우저에서 Canvas에 로그인한 것과
  같은 권한이다. 이 서버가 쓰는 범위(읽기 GET)보다 훨씬 넓다.
- **왜:** 학교가 과제·공지·강의계획서에 대해 이보다 좁은 자격 증명을 주지 않는다.
- **어디에 쓰는가:** `LmsCanvasConnector`의 GET 다섯 종류뿐이다. 과제 목록·단건, 공지 목록·단건,
  강의계획서, 그리고 세션 확인용 `users/self`다.
- **얼마나 사는가:**
  - 로그인이 성공하면 jar에 "Canvas 세션 확립" 기록을 남긴다. 기록의 기한은 LearningX 토큰
    (`xn_api_token`, JWT, 약 2시간)의 `exp`이고, `exp`를 읽을 수 없으면 2시간이다.
    - 이 기록은 쿠키 모양으로 저장한다. 그래서 jar 형식과 롤백은 그대로다.
    - 어떤 요청도 맞을 수 없는 도메인을 쓰고, 모든 Cookie 헤더에서 뺀다. 그래서 어디에도 보내지 않는다.
  - Canvas 세션 쿠키(`_normandy_session`, `_legacy_normandy_session`, `log_session_id`, `_csrf_token`,
    `pseudonym_credentials`)의 만료는 이 기한을 넘지 못한다.
    - jar가 쿠키를 받을 때마다(`apply`, 응답 병합) 적용한다. 로그인 뒤 Canvas가 만료 없는 새
      `_normandy_session`을 다시 줘도 같다.
    - 그래서 기한 뒤에는 어느 요청에도 이 쿠키가 실리지 않는다(다운로드·HEAD 포함).
  - 목록 캐시와 소유권 확인은 같은 토큰 만료에서 닫힌다(ADR 0105). 그래서 토큰이 만료된 뒤에는
    Canvas 세션이 쓰일 경로가 없다.
- **어떻게 버리는가:** 로그아웃·연결 해제는 세션 jar 전체를 지운다. 다시 로그인하면 새 jar로 바뀐다.
- **남는 한계:** Canvas 서버 쪽 세션은 Canvas가 만료시킬 때까지 살아 있다. 서버 쪽 로그아웃은 GET이
  아닌 요청이라 호출하지 않는다. 우리 쪽 사본은 위와 같이 지워지거나 만료된다.

### 비밀번호·키·암호문 다루기

from_cc 페이지가 주는 값은 학생의 SmartID 비밀번호가 아니다. 학교가 브라우저에 넘기는 Canvas 로그인용
비밀번호(32자, 암호화되어 페이지에 실림)와 그 복호화 키다. 그래도 자격 증명이므로 다음을 지킨다.

- 페이지는 바이트 배열로만 읽는다(최대 512 KiB).
  - `loginCryption(` 호출의 두 인자(암호문, PEM 키)는 바이트로 잘라낸다.
  - 원본 페이지의 그 구간은 공백으로 덮는다. 그다음에야 폼 파싱을 위해 문자열로 만든다.
- 복호화는 JDK만 쓴다(`KeyFactory`, `Cipher "RSA/ECB/PKCS1Padding"`). 새 의존성은 없다.
  - 페이지의 PKCS#1 키(`BEGIN RSA PRIVATE KEY`)는 PKCS#8 `PrivateKeyInfo`로 감싼다. DER 길이 계산을
    포함해 20줄이다.
  - 평문이 1~256바이트의 출력 가능한 ASCII가 아니면 `DECRYPT_FAILED`다.
- 비밀번호는 `String`이 되지 않는다. 폼 본문은 비밀번호 바이트를 직접 percent-encoding해 만든 바이트
  배열이다. 바이트 배열은 모두 `finally`에서 0으로 지운다.
  - 대상: 암호문, 키 텍스트, DER, 평문, 요청 본문, 페이지.
  - 페이지는 우리 버퍼 하나로 읽고 지운다. 중간 복사본을 만드는 `readNBytes`는 쓰지 않는다.
  - JDK가 지우게 해 주지 않는 것은 남는다: `PrivateKey` 객체 내부의 BigInteger, HttpClient 내부 수신
    버퍼(페이지 원문의 암호문·키 포함), Cipher 내부 상태.
  - RSA 키는 4,096비트까지만 쓴다. 더 크면 `decrypt_failed`다(16,384비트 키의 복호화 비용 차단).
- 로그·예외·`toString()`에 들어가지 않는다.
  - 모든 실패는 고정된 결과 코드 하나로 끝난다. 예외 메시지와 원인은 버린다.
  - `java.net.http` 요청 로깅(`jdk.httpclient.HttpClient.log`)은 켜지 않는다.
  - 테스트가 모든 로그 줄과 저장된 jar에 비밀번호·키·암호문이 없는지 확인한다.
- 저장되는 것은 결과 쿠키뿐이다. 기존 암호화 jar 경로(`LmsSessionStore`, AES-GCM)를 탄다.
- `sToken`·`sIdno`는 지금처럼 gw-cb 요청의 Cookie 헤더로만 보낸다. jar에는 넣지 않는다.
  - 이번에 바뀐 점: 1단계의 표시 쿠키와 함께 Cookie 헤더 하나로 묶어 보낸다. 쿠키 핸들러 없는 클라이언트로
    보내므로 헤더가 둘로 나뉘지 않는다.

### 목적지 검증

페이지의 스크립트 주소와 폼 action은 공격자가 바꿀 수 있는 문자열로 본다.

- callback 주소: LMS origin(`gw-callback-url`의 origin)이어야 한다.
- from_cc 주소는 다음을 모두 만족해야 한다.
  - Canvas origin(`canvas-base-url`)의 scheme·host·port
  - 경로가 정확히 `/learningx/login/from_cc`
  - 질의가 `result=`로 시작
  - userinfo·fragment 없음
- 폼 action은 다음을 모두 만족해야 한다.
  - Canvas origin
  - 경로가 정확히 `/login/canvas`
  - 질의·fragment·userinfo 없음
  - method는 `post`
- 모든 요청은 기존 jar 허용 목록(lms·canvas·commons) 안에 있어야 한다.
- 비밀번호는 위 검증을 통과한 `/login/canvas`에만 보낸다. 검증이 실패하면 아무 요청도 보내지 않는다.
- 로그인 POST의 응답이 다음을 모두 만족할 때만 성공이다.
  - 3xx
  - Location이 Canvas origin이고 질의에 `login_success=1`
  - jar에 `_normandy_session`

### 실패해도 로그인은 나빠지지 않는다

| 단계에서 벗어남 | 결과 코드 | 이어지는 동작 |
|---|---|---|
| 꺼짐(`SSUAI_LMS_CANVAS_SESSION_ENABLED=false`) | `disabled` | gw.php를 부르지 않는다. 지금의 LearningX 로그인 그대로 |
| gw.php가 3xx·표시 쿠키를 주지 않음 | `start_failed` | 같은 시도를 지금의 흐름으로 진행 |
| callback이 Canvas 로그인 페이지가 아님 | `not_canvas_login` | 아래 대체 경로 |
| 페이지 200 아님·512 KiB 초과·입출력 오류 | `page_failed` | 아래 대체 경로 |
| from_cc 주소·폼 action 검증 실패 | `untrusted_target` | 아래 대체 경로, 비밀번호 전송 없음 |
| 폼·필드·`loginCryption` 호출 없음 | `form_missing` | 아래 대체 경로 |
| 복호화 실패 | `decrypt_failed` | 아래 대체 경로 |
| POST가 `login_success` redirect가 아님 | `login_rejected` | Canvas 쿠키를 지우고 아래 대체 경로 |
| Canvas 단계 시간 예산(10초, `canvas-session-budget`) 초과 | `timed_out` | 아래 대체 경로 |
| 예상 못한 예외 | `unexpected` | 아래 대체 경로 |

- **`established`가 아니면 어떤 경우든** Canvas 단계 중 jar에 들어온 Canvas 세션 쿠키를 모두 지운다
  (`finally`).
  - POST 응답이 Set-Cookie 뒤 본문 중간에 끊겨 예외로 끝난 경우도 같다.
  - 확립되지 않은 Canvas 쿠키는 저장되지 않는다.
- Canvas 단계 전체(시작·callback·from_cc·POST)는 시간 예산 하나를 나눠 쓴다.
  - 요청마다 남은 예산과 기존 요청 timeout 중 짧은 것을 쓴다. JDK는 이 timeout을 응답 헤더까지에만
    적용한다.
  - 그래서 페이지 본문을 읽는 동안에도 바이트가 올 때마다 예산을 확인한다. 조금씩 흘러 들어오는 본문도
    예산에서 끊긴다(`timed_out`).
  - 즉 예산이 묶는 것은 요청 시작과 흘러 들어오는 본문이다.
  - 본문이 아예 멈춰 바이트가 오지 않는 경우는 예산이 아니라 기존 요청의 읽기 동작에만 묶인다. 기존
    LearningX 경로와 같다. 별도 감시 스레드는 두지 않는다.
- 시작 단계와 gw-cb 헤더 구성의 예상 못한 예외(설정 오류, 쓸 수 없는 쿠키 값)도 대체 경로로 간다.
  gw-cb 헤더가 표시 쿠키 때문에 만들어지지 않으면 표시 쿠키 없이 이전과 같은 헤더로 보낸다.

**대체 경로.**
- from_cc가 이미 `xn_api_token`을 줬으면(4단계까지 간 경우) 그대로 저장한다.
- 아니면 같은 로그인 시도 안에서 gw-cb가 준 `result`로 지금의 2~4단계를 진행한다. 2~4단계는
  callback 페이지, `from_cc?result=`, dashboard다.
- **sToken을 다시 쓰지 않는다.** gw-cb는 시도마다 한 번만 부른다. 실측에서 sToken이 몇 번 재사용되긴
  했지만 그것에 기대지 않는다.

**기록.**
- 결과마다 `lms.canvas.session{outcome}` counter를 올린다. 태그 값은 위 표의 닫힌 집합이다.
- 한 줄을 남긴다: `lms canvas session not established: outcome=<코드>`. 성공은 info다.
- HTML·값은 남기지 않는다.
- 대시보드에서 `established`가 줄고 다른 코드가 늘면 학교가 페이지를 바꾼 것이다.

### 쓰임을 구조적으로 좁힌다

- **쓰기 요청은 로그인 POST 하나뿐이다.** `LmsCanvasWebLogin` 안에서, 로그인 때, 저장 전의 jar로만
  보낸다. 그 밖의 LMS 요청은 모두 GET이거나 HEAD다.
- **Canvas REST 읽기는 `LmsHttpSession.getCanvasJson` 하나다.**
  - GET만 한다.
  - 경로가 `/api/v1/`로 시작하지 않으면 요청 전에 거절한다.
  - 다음 페이지 링크도 같은 메서드를 다시 거친다.
- **쿠키 범위 규칙에 따라 Canvas 호스트로 가는 모든 요청에 Canvas 세션 쿠키가 실린다.** 브라우저와 같다.
  - 대상: LearningX API GET(`/learningx/api/...`), Canvas origin의 다운로드·크기 확인 HEAD, 신뢰 origin
    안의 redirect hop.
  - 모두 GET·HEAD다.
- 임의 요청을 보내는 범용 helper는 없다.

### 세션 만료와 다시 로그인

Canvas가 세션 수준에서 거절하면 다음과 같이 처리한다. 세션 수준 거절은 `user authorization required`,
로그인 페이지, 또는 항목 단위 401 뒤 `users/self`도 거절한 경우다(ADR 0105).

- **로그인 때 Canvas 세션을 받았던 경우**(jar의 "Canvas 세션 확립" 기록이 기한 안):
  - 판정은 쿠키 존재가 아니라 이 기록으로 한다. Canvas가 아무 응답에나 주는 익명 `_normandy_session`이
    있어도, 확립되지 않은 로그인에서는 다시 로그인을 안내하지 않는다.
  - Canvas 세션이 만료된 것이므로 `AUTH_REQUIRED`(다시 로그인)를 돌려준다.
  - LearningX 세션 상태는 바꾸지 않는다. 다른 LMS 도구는 계속 동작한다.
- **받지 못했던 경우**(꺼짐·실패): 지금처럼 `LMS_API_UNAVAILABLE`이다.
  - 그래서 Canvas 로그인이 안 되는 상황에서 "다시 로그인" 안내가 끝없이 반복되지 않는다.

시간 순서로 보면 다음과 같다.

- 토큰 만료(약 2시간) 전에 Canvas 세션이 먼저 끝나면 → `AUTH_REQUIRED`
- 토큰이 먼저 끝나면 → 목록 캐시·소유권 확인이 토큰 만료에서 먼저 닫혀 `AUTH_REQUIRED`. Canvas 쿠키도
  같은 시각에 jar에서 만료된다.

Canvas 서버 쪽 세션 수명은 아직 측정하지 않았다.

### 그 밖에

- `LmsCookies.toString()`은 쿠키 값을 출력하지 않는다. 세션 키의 지문과 버전만 남긴다.
- 성공 경로는 이전의 dashboard hop을 건너뛴다. 그래서 `coursecatalog_*`, `laravel_token`,
  `XSRF-TOKEN`이 없을 수 있다. 이 이름을 쓰는 코드는 없다. 운영에서 지켜본다.
- 웹↔MCP 세션 복사(기존 방식)를 하면 각 사본이 Canvas 세션을 따로 가진다. 한쪽 로그아웃은 다른 사본을
  지우지 않는다. 다만 각 사본도 위 기한 뒤에는 Canvas 쿠키를 보내지 않는다.

---

## 검토한 대안

- **LearningX만 유지하고 도구를 내린다:** 소유자의 목적(본인 LMS 전체로 학습)을 이루지 못한다.
- **사용자에게 Canvas 접근 토큰을 직접 만들어 붙여 넣게 한다:** 학교 Canvas가 사용자 access token 발급을
  열어 두었는지 확인되지 않았다. 학생에게 맡기는 절차도 실용적이지 않다.
- **브라우저(헤드리스)로 로그인한다:** 같은 일을 훨씬 큰 의존성과 공격면으로 한다.

---

## 검증

- `LmsCanvasWebLoginTests`
  - 실제와 같은 모양의 페이지를 MockWebServer로 서빙한다. RSA 키 쌍은 테스트가 만든다.
  - 성공 경로: Canvas 쿠키가 저장되고, 저장된 세션으로 Canvas REST GET이 200이다. LearningX 토큰도 함께
    저장되고 from_cc는 한 번만 부른다.
  - 벗어남마다 확인하는 것: 로그인 성공, Canvas 쿠키 없음, 해당 결과 코드의 메트릭과 로그.
  - 믿을 수 없는 from_cc·action에는 다른 서버로 요청이 한 건도 가지 않는다.
  - 모든 로그 줄과 저장된 jar에 비밀번호·키·암호문·sToken이 없다.
  - 꺼짐 스위치, Canvas 쿠키 만료가 토큰 만료로 줄어드는 것, PKCS#1→PKCS#8 변환, 폼 percent-encoding도
    확인한다.
- `LmsCourseworkServiceTests`: Canvas 세션을 받았던 jar의 세션 수준 거절은 `LmsSessionExpiredException`
  (`AUTH_REQUIRED`)이다.
- `LmsHttpSessionTests`: `/api/v1/` 밖의 경로에는 요청이 나가지 않는다.
- 운영 확인은 소유자 로그인으로 한다. 배포 뒤 다시 로그인한 다음, 다음을 본다.
  - `read_lms_syllabus`
  - `get_lms_course_assignments`
  - `lms.canvas.session{outcome="established"}`

---

## 트레이드오프와 재검토 조건

- 서버가 학생의 Canvas 웹 세션을 최대 약 2시간 쓸 수 있는 형태로 보관한다. 피해 범위는 이 세션이
  유출됐을 때 그 시간 동안 학생의 Canvas 계정으로 할 수 있는 모든 것이다. 보관은 기존 암호화 jar와 같다.
- 학교가 페이지 모양을 바꾸면 `established`가 사라지고 도구는 `LMS_API_UNAVAILABLE`로 돌아간다.
  로그인 자체는 영향받지 않는다.
- 학교가 더 좁은 자격 증명을 주거나 이 경로를 막으면 이 ADR을 다시 본다.
