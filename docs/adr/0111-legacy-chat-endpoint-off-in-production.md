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

## 첫 적용 실패와 원인 (2026-12-17)

- 01:19 UTC에 운영 환경 값을 `off`로 바꾸고 백엔드를 다시 띄웠더니 시작에 실패했다. 01:20에 값을 되돌렸고 01:21에
  정상으로 돌아왔다. 백엔드가 응답하지 않은 시간은 약 2분이다(정상 재시작도 1분쯤 걸린다).
- 원인: 도서관 연결 세 개(`LibraryBookConnectorConfig`, `LibrarySeatConnectorConfig`,
  `LibraryReservationConnectorConfig`)가 주입받는 `RestClient.Builder` 빈이 채팅 설정(`LlmProviderConfig`,
  `chat=llm` 조건) 안에만 선언돼 있었다. 이 저장소에는 Spring Boot의 `RestClient.Builder` 자동 설정이 없다.
- 놓친 이유: 처음 넣은 시작 테스트는 test 프로필의 mock 연결로만 떴다. 실제 연결을 켜지 않아 이 의존이 드러나지 않았다.
- 고친 것: 빌더 빈을 조건 없는 `RestClientBuilderConfig`로 옮겼다. `ChatOffStartupTest`는 도서관 실제 연결 네 개를
  켜고 뜬다(HTTP 클라이언트만 만들고 호출은 하지 않는다. 테스트에서는 주기 작업이 꺼져 있다).
- `chat=llm` 조건으로만 생기는 빈의 다른 사용처는 `AdminResilienceController`의 `Optional<LlmProviderChain>` 하나뿐임을
  다시 확인했다.
- 테스트로 확인하지 못하는 것: u-SAINT·LMS·공지·학사 실제 연결까지 모두 켠 시작. 이 연결들은 뜰 때 학교 쪽을
  읽을 수 있어 테스트에 넣지 않았다. 운영 적용은 실패하면 바로 되돌리는 순서로 한다.

## 검증

- `ChatOffStartupTest`: `off`와 도서관 실제 연결 네 개로 애플리케이션이 뜨고 `ChatController`·`ChatService` 빈이 없다.
  빌더를 옮기기 전에는 운영과 같은 오류로 실패했다.
- `ProdConfigValidatorTest.chatOffNeedsNoLlmProviderKey`.
