# ADR 0111 — 운영에서 예전 `/api/chat`을 끈다

- 상태: 채택 (2026-12-17)
- 관련: 0025(LLM provider 차단기), 0051(채팅 개인 도구 호출), 0060(채팅 읽기 전용 경계)
- 범위: `ChatController`, `ProdConfigValidator`, `application-prod.yml`

## 배경

웹 챗봇은 ssuAgent가 맡는다. 백엔드의 `POST /api/chat`은 그 전에 쓰던 경로이고 웹 화면은 더 이상 부르지 않는다.
운영에서는 `ssuai.connector.chat=llm`으로 켜져 있었다. 2026-12-17에 운영 기록을 보니 최근 72시간 호출은 0건이었다.

이 경로는 로그인한 사용자의 대화와 개인 도구 조회 결과(성적, 과제 등)를 Gemini·Groq·Cerebras·Mistral·OpenRouter로
보낼 수 있다. 웹의 개인정보 처리방침은 챗봇 처리 위탁처로 Anthropic만 적는다. 쓰지 않는 경로 하나 때문에 처리방침과
실제가 어긋나 있었다.

## 결정

운영자가 끄기로 정했다(2026-12-17). 처리방침에 제공자를 더 적는 안은 택하지 않았다.

- `ssuai.connector.chat`에 `off` 값을 둔다. `off`이면 `ChatController`를 등록하지 않는다. `ChatService` 구현은
  `mock`과 `llm`에만 조건이 걸려 있어 `off`에서는 채팅 관련 빈이 하나도 없다. `/api/chat`은 404가 된다.
- 운영 프로필의 기본값을 `llm`에서 `off`로 바꾼다. 환경 변수 `SSUAI_CONNECTOR_CHAT`으로 다시 켤 수 있다.
- `mock`을 쓰지 않은 이유: 운영 프로필은 mock 연결을 거부한다(`ProdConfigValidator`). 그 규칙을 풀지 않았다.
- `ProdConfigValidator`의 「LLM 제공자 키가 하나는 있어야 한다」는 `off`일 때 검사하지 않는다.

## 결과

- 운영 백엔드는 채팅 목적으로 외부 LLM을 부르지 않는다. 학사 규정 검색의 Gemini 임베딩은 별개이며 그대로다.
- 운영 환경의 LLM 제공자 키들은 쓰이지 않는다. 지우는 것은 운영자 몫으로 남긴다.
- 다시 켜려면 처리방침의 위탁 표를 먼저 고쳐야 한다.
- `/api/chat`의 IP당 한도 규칙과 MCP 도구 주석의 「챗봇 경로」 언급은 그대로 두었다. 로컬·테스트의 `mock`·`llm`은 그대로 동작한다.

## 검증

- `ChatOffStartupTest`: `off`로 애플리케이션이 뜨고 `ChatController`·`ChatService` 빈이 없다.
- `ProdConfigValidatorTest.chatOffNeedsNoLlmProviderKey`.
