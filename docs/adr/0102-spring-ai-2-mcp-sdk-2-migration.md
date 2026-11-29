# ADR 0102 — Spring AI 2.1 / MCP Java SDK 2.2 전환

- 상태: 채택 (2026-11-29)
- 관련: 0010(MCP self-dogfood), 0011(MCP 도구 동적 탐색), 0018(Streamable HTTP), 0086(confirm_action 비동기),
  [security-followups R8/R9](../security-followups.md)

## 배경

`spring-ai-bom 1.1.x`는 MCP Java SDK 0.18.x를 고정했고, SDK 2.x와 Spring AI 2.0 dependabot PR(#257~#260,
#277, #278, #286)은 컴파일 실패로 닫혔다. 2026-07 스파이크(R8)는 세 가지 재시도 게이트를 남겼다.
① `AUTH_REQUIRED`가 `isError=false`로 나갈 것, ② 도구 annotation 주입을 공개 API로 옮길 것,
③ `McpSelfDogfoodTests`가 wire에서 annotation을 확인할 것. Boot는 이미 4.2.0이고, Spring AI 2.1.0은
Boot 4.2.0으로 빌드되며 SDK `io.modelcontextprotocol.sdk:mcp 2.2.0`을 관리한다.

## 결정

1. `spring-ai-bom`을 2.1.0으로 올리고 SDK 버전은 BOM에 맡긴다. 0.18.5 constraints는 제거한다.
   WebMVC transport는 `org.springframework.ai:mcp-spring-webmvc`로 옮겨졌고, 두 artifact 모두
   GHSA-hv2w-8mjj-jw22 수정 이후 버전이다.
2. 도구 등록은 `McpServerConfig`의 `List<SyncToolSpecification>` bean이 맡는다.
   `McpToolUtils.toSyncToolSpecification`으로 변환한 뒤 annotation과 Kafka tool-call 계측을 씌운다.
   Spring AI 기본 converter는 `spring.ai.mcp.server.tool-callback-converter=false`로 끈다.
   `SyncSpecification.tools`를 리플렉션으로 고치던 코드와 제거 예정 `McpSyncServerCustomizer`는
   `McpServerCustomizer<McpServer.SyncSpecification<?>>`로 대체했다.
3. SDK 2.x의 기본 입력 검증을 끈다(`validateToolInputs(false)`). 켜 두면 잘못된 타입이나 정의되지 않은
   인자를 SDK가 `isError=true`로 직접 응답한다. 0.18에서는 도구가 인자를 받아 `INVALID_SESSION` 같은
   자체 상태 envelope을 반환했으므로 그 계약을 유지한다.
4. `inputSchema`의 `$schema` 키를 제거한다. SDK 2.x는 스키마를 `Map`으로 그대로 보관해 생성기가 붙인
   `$schema`가 `tools/list`에 새로 나타난다. 0.18 출력과 같게 유지해 기존 클라이언트와 LLM 함수 스키마
   변환기가 받는 모양을 바꾸지 않는다.

## 검증

- 전환 전·후 로컬 `bootRun`(mock connector)에서 `initialize → tools/list` 스모크: full 52개, PlayMCP
  profile 9개로 같고, 이름·`inputSchema`·annotation이 모두 같다.
- 프로토콜 협상: SDK 2.2.0도 `2024-11-05`, `2025-03-26`, `2025-06-18`, `2025-11-25`를 지원한다. 요청한
  버전이 목록에 있으면 그대로 돌려주고, 모르는 버전이면 `2025-11-25`로 응답한다. 전환 전과 같다.
- `AUTH_REQUIRED`, `NO_SESSION`, `INVALID_SESSION`은 계속 `isError=false`다(게이트 ①).
  `McpSelfDogfoodTests`가 wire에서 annotation과 `$schema` 부재를 확인하고(게이트 ②·③), 입력 검증을
  끈 상태와 `AUTH_REQUIRED`를 확인한다.

## 트레이드오프와 재검토 조건

- 도구 결과 JSON은 Spring AI 2.x의 Jackson 3 mapper로 직렬화된다. 그래서 `LocalDate`/`LocalDateTime`이
  배열(`[2026,11,29]`) 대신 ISO-8601 문자열로 나간다. REST API와 같은 표현이다. 내부
  `ToolResultCompactor`는 이전에 배열 날짜를 버렸지만 이제 날짜를 유지한다. ssuAgent는 날짜 모양을
  파싱하지 않는다.
- `tools/list` 순서는 converter의 HashMap 순서에서 도구 클래스 등록 순서로 바뀐다. MCP 계약상 순서는
  의미가 없다.
- SDK 입력 검증을 다시 켜려면 도구별 자체 오류 envelope과 클라이언트(ssuAgent, PlayMCP, Claude/ChatGPT)
  처리를 먼저 맞춰야 한다.
