# ADR 0112 — 웹 u-SAINT 로그인은 시작한 브라우저만 끝낼 수 있다

- 상태: 채택 (2026-12-17)
- 관련: 0095(SSO callback 1회용 code 교환), 0110 보완 12(MCP 연결 링크 확인)
- 범위: `SaintSsoCallbackController`, `AuthController`, `AuthExchangeCodeStore`, `WebLoginState`, 웹(`ssuAI`)의 로그인 화면

## 배경

웹 로그인은 SmartID에서 돌아온 `sToken`·`sIdno`를 확인하고 1회용 code를 내준 뒤, 웹 화면이 그 code를
`POST /api/auth/exchange`로 바꿔 세션을 만든다(ADR 0095). 이 흐름에는 「누가 로그인을 시작했는가」가 없었다.

공격자가 자기 계정으로 SmartID를 통과한 뒤 callback 주소를 열지 않고 다른 사람에게 보내면, 그 사람의 브라우저가
공격자 계정으로 로그인된다(로그인 CSRF). 피해자가 그 상태로 도서관을 연결하거나 채팅을 쓰면 기록이 공격자 계정에
남는다. 2026-12-15 점검에서 찾았고 운영자가 2026-12-17에 넣기로 정했다.

## 결정

로그인을 시작한 브라우저만 아는 값을 두고, 세션을 내줄 때 그 값을 확인한다.

1. 로그인 화면이 무작위 nonce(32바이트)를 만들어 쿠키 `ssuai_login_nonce`에 둔다(`Path=/auth/return`, 15분).
   `state` = nonce의 SHA-256(base64url)만 `GET /api/auth/saint/sso-init?state=...`로 보낸다.
2. `sso-init`은 `state`를 `apiReturnUrl`에 실어 SmartID로 보낸다. `state`가 없으면 로그인 화면으로 되돌려 다시
   시작하게 하고(`/auth/login?restart=1`), 형식이 틀리면 오류 화면으로 보낸다.
3. callback은 `state`가 없거나 형식이 틀리면 SmartID 토큰을 쓰지 않고 거절한다. 맞으면 1회용 code와 함께
   `state`를 저장한다.
4. `exchange`는 요청의 `nonce`를 해시해 저장된 `state`와 같을 때만 세션을 내준다. 다르거나 없으면 401이고 code는
   소모된다.

nonce 원문은 브라우저를 떠나지 않는다. SmartID, 주소 표시줄, 서버 기록에는 해시만 지나간다.

### 왜 이 방식인가

- callback에서 쿠키를 확인하는 방식(MCP 연결 링크가 쓰는 방식)은 택하지 않았다. 웹 로그인의 `sso-init`과 callback은
  Vercel 프록시를 거치고, 프록시를 지나는 302 응답의 `Set-Cookie`는 이전에 실제로 유실됐다(ADR 0095).
  `exchange`는 쿠키가 안정적으로 오가는 것이 확인된 경로다.
- nonce를 쿠키에 둔 이유: SmartID에서 새 탭으로 돌아와도 읽힌다. `sessionStorage`는 탭이 바뀌면 사라진다.
- LMS 웹 로그인(`/api/auth/lms/*`)은 바꾸지 않았다. 웹 세션을 만들지 않고, LMS 세션을 `sIdno` 본인 계정에만
  붙인다. 남의 callback을 열어도 여는 사람의 계정에는 아무것도 붙지 않는다.

### SmartID가 돌려주는 주소 모양

SmartID는 우리 주소에 이미 `?state=...`가 있어도 `?sToken=...&sIdno=...`를 그대로 덧붙인다. 그래서 `state` 값이
`<state>?sToken=<토큰>`으로 오고 `sToken`은 비어 있다. MCP callback이 운영에서 같은 모양을 풀어 쓰고 있고
(`McpSaintAuthController`, 운영 로그인 성공 기록 있음), `WebLoginState.untangle`이 같은 규칙으로 푼다. Vercel
프록시는 이 값을 `%3F`·`%3D`로 다시 인코딩해 넘기는데, 풀면 같은 문자열이다(2026-12-17 로컬 Next 서버로 확인).

### 끄는 스위치

`ssuai.auth.web-login-state-required`(환경 변수 `SSUAI_AUTH_WEB_LOGIN_STATE_REQUIRED`, 기본 `true`)를 `false`로 두면
이전 흐름 그대로다. `state`를 SmartID로 보내지도, 확인하지도 않는다. 학교 로그인이 `state`를 돌려주지 않게 바뀌는
경우에 쓴다. 끈 뒤에도 callback은 덧붙은 토큰을 계속 풀어 읽는다. 끄기 전에 시작한 로그인이 `state`를 달고
돌아오기 때문이다.

웹을 이전 버전으로 되돌릴 때는 이 스위치를 먼저 끈다. 이전 로그인 화면은 `state`를 보내지 않고 `restart=1`도
모르기 때문에, 켜 둔 채로 되돌리면 로그인이 되지 않는다.

### 배포 순서

웹을 먼저 배포한다. 이전 백엔드는 `state` 쿼리와 `nonce` 필드를 무시한다(운영에서 확인: 틀린 code에 400이 아니라
401). 그다음 백엔드를 배포한다. 배포 전에 열어 둔 로그인 화면에서 누르면 `state`가 없어 로그인 화면으로 돌아오고,
새 화면이 자동으로 다시 시작한다.

## 결과

- 남이 만든 callback 주소나 `/auth/return?code=...` 주소로는 로그인되지 않는다.
- 로그인 화면은 스크립트가 있어야 로그인을 시작할 수 있다(Web Crypto 필요, HTTPS 또는 localhost).
- 두 탭에서 동시에 로그인을 시작하면 먼저 시작한 쪽은 실패한다. 다시 누르면 된다.
- 남은 위험: 로그인을 시작만 하고 끝내지 않은 사람의 `state`를 15분 안에 알아낸 공격자는 그 `state`로 자기
  로그인을 만들어 보낼 수 있다. `state`는 주소에 실려 프록시와 SmartID의 접근 기록에 남는다.
- 주소를 `vercel.app`이 아닌 자체 도메인으로 옮기면 형제 서브도메인이 nonce 쿠키를 심을 수 있다. 그때는 쿠키를
  `__Host-` 접두사와 `Path=/`로 바꾼다. 지금은 `vercel.app`이 공개 접미사 목록에 있어 다른 사이트가 심지 못한다.
- 거절은 `event=web_login_callback_refused`, `event=web_login_exchange_refused` 로그로 남는다. 토큰·학번은 적지 않는다.

## 확인

- `WebLoginStateTests`, `SaintSsoCallbackControllerTests`(덧붙은 토큰 풀기, `state` 없는 callback은 토큰을 쓰지 않음),
  `AuthControllerTests`(nonce 없음·다름·`state` 없는 code 모두 401), `AuthExchangeCodeStoreTests`.
- 웹: Playwright로 로그인 시작 주소의 `state`가 쿠키 nonce의 SHA-256인지, 교환 요청에 nonce가 실리고 쿠키가
  지워지는지 확인.
- 확인하지 않은 것: 실제 SmartID를 거친 로그인. 학교 계정이 필요해 운영자가 배포 뒤 확인한다.
