# 보안 후속 작업 (security follow-ups)

> 2026-06 보안 remediation의 후속 레지스터. **열려 있는 항목**과 **종결·기각 결정 기록**을 분리해 관리한다. 배포 완료된 제어의 전체 색인은 `docs/security.md` §14-1.

---

## 열려 있는 항목

### 1. Mistral 학습 opt-out attestation (P2-Z) — 사용자 액션 대기

- **무엇**: `SSUAI_MISTRAL_TRAINING_OPT_OUT_CONFIRMED=true` 설정.
- **왜 대기**: 사용자가 Mistral 계정에서 실제로 학습 opt-out을 확인해야 하는 attestation이라 임의로 플립할 수 없다. prod env-var 변경은 사용자 확인 필요.

---

## 종결·기각 결정 기록 (요약 + 근거 링크)

| # | 항목 | 결론 | 근거 |
|---|---|---|---|
| R1 | k8s NetworkPolicy egress 제한 | **기각(k3s 당시) → 2026-10-15 k3s 폐기로 종결**(현재는 단일 VM Docker Compose, DB·Redis·Kafka는 호스트 포트 없는 internal 네트워크 — [ADR 0101](adr/0101-single-vm-docker-compose-timer-pull.md)). 당시 판단 — k3s 내장 kube-router는 FQDN egress 미지원(IP/CIDR만)이고 egress 대상 ~20개(LLM 9·학교 11)가 전부 동적 CDN IP라 CIDR allowlist는 IP 회전마다 조용히 사망. default-deny 시 앱 대부분 마비. 진짜 해법 = **Cilium CNI 교체 후 FQDN/DNS-aware egress**(단일노드 프로젝트엔 과투자). ingress-only NP도 staging 없는 단일노드에서 위험 대비 가치 marginal. 기술적 근거: "왜 egress를 안 막았나" → CNI 제약 + SaaS 동적 IP 현실 + Cilium 대안 제시 | 2026-06-30 결정 |
| R2 | 컨테이너 read-only rootfs | ✅ **적용·prod 검증**(rootfs 쓰기 차단 + `/tmp` emptyDir, JNA/rusaint FFI 동작 확인) | [ADR 0066](adr/0066-readonly-rootfs.md) |
| R3 | DB 무결성·retention (#27) | ✅ **retention 잡 배포**(terminal 행 일일 정리 180/30/30일). CHECK/FK 제약은 **의도적 미적용** — status CHECK는 enum 추가와 어긋나면 정상 쓰기 차단(ADR 0055 기각 유지), FK는 retention delete-coupling 충돌 | [ADR 0072](adr/0072-db-retention-scheduled-job.md) · ADR 0055 |
| R4 | LMS capability 토큰 1회성 | ✅ **적용**(스트림 전 READY→DOWNLOADED 원자 선점, 동시 요청 단일 승자와 이후 replay 차단) | [ADR 0067](adr/0067-lms-single-use-download-token.md) |
| R5 | ssu-ai-service `/v1/embeddings` 인증 | ✅ **완료·prod 배포**(Bearer 헤더 이동 + 인바운드 `X-API-Key` fail-closed + 에러 비반사; 2026-07-03 Let's Encrypt ingress로 외부 개통, 무키 401 실측) | ssu-ai-service README |
| R6 | 대형 클래스 리팩터 (#31) | **기각** — ADR 0051/0052에서 dispatcher/evaluator 책임 분리를 이미 적용했다. 같은 패턴을 다시 적용하면 동작 이점 없이 대규모 diff와 회귀 위험만 늘어난다. | 2026-06-30 결정 |
| R7 | cosmetic 응답 포맷 | **기각** — 기술적 근거 없음 + 클라 계약 변경 위험. 의미 있는 빈-결과 신호는 ADR 0053으로 이미 처리 | 2026-06-30 결정 |
| R8 | spring-ai 2.0 / MCP SDK 2.0 (#113) | ✅ **완료(2026-11-29)** — 2026-07-03 NO-GO의 세 게이트를 충족해 `spring-ai-bom 2.1.0`(SDK 2.2.0)으로 전환했다. ① `AUTH_REQUIRED`·`NO_SESSION`·`INVALID_SESSION`은 `isError=false` 유지, SDK 기본 입력 검증은 꺼서 도구 자체 envelope 계약을 보존 ② annotation 주입을 리플렉션에서 공개 API(`List<SyncToolSpecification>` bean)로 이관 ③ `McpSelfDogfoodTests`가 wire annotation·`$schema` 부재·`AUTH_REQUIRED` non-error를 단언. 이전 기록: 2026-07-02 스파이크 · PR #113 코멘트 | [ADR 0102](adr/0102-spring-ai-2-mcp-sdk-2-migration.md) |
| R9 | MCP SDK 2.0 단독 bump (#111/#112/#114) | **superseded 닫음** — `spring-ai-bom 1.1.7`이 고정하는 SDK 0.18.x와 충돌. 2026-11-29 R8 전환으로 SDK 버전은 Spring AI BOM이 관리한다 | [ADR 0102](adr/0102-spring-ai-2-mcp-sdk-2-migration.md) |
| R10 | ssuAgent `/agent` opt-in 인증 | ✅ **활성화·3중 검증**(익명 401 / 유효키 422 / Vercel 프록시 E2E 일치) | ssuAgent ADR 0009 |
| R11 | ssuAgent thread 인증 바인딩 (S4) | ✅ **완료** — `thread_owners` claim 바인딩, prod IDOR 실측 403. ssuAI는 로그아웃 시 thread id 초기화(2026-07-03 `useSaintAuth.logout()`으로 이동해 탭 무관 보장) | ssuAgent ADR 0010 |
| R12 | `get_notice_detail` SSRF allowlist (M1) | ✅ **완료** — host allowlist + 수동 hop 루프 리다이렉트 재검증(fetch 전 검증, ≤5 hop) | 2026-06-30 · 2026-07-02 |
| R13 | 도서관 debug/내부 카운터 노출 (M2) | ✅ **완료** — public tool에서 `debug` 파라미터 제거 + 내부 카운터 4종 응답 제거 | 2026-06-30 |
| R14 | 명시 MCP 세션이 transport로 fallback하는 P0 | ✅ **완료** — authoritative resolver가 explicit ID를 정확히 검증하고, invalid/invalidated는 `INVALID_SESSION`, transport 불일치는 `SESSION_MISMATCH`로 fail-closed. LMS export/action/wait/capability owner도 exact MCP session으로 제한. 28개 private MCP HTTP 회귀 + 52-tool inventory가 release gate | [ADR 0098](adr/0098-authoritative-mcp-session-resolution.md) · 2026-07-14 |
| R15 | 멀티포드 claim/lease와 shared rate-limit | ✅ **완료** — k3s 시절 backend replicas=2/HPA 2~3에 맞춰 outbox·LMS export worker는 `FOR UPDATE SKIP LOCKED` claim/lease, inbound/Pyxis 한도는 Redis shared limiter를 사용한다. 2026-10-15부터 인스턴스 1개로 운영해([ADR 0101](adr/0101-single-vm-docker-compose-timer-pull.md)) replica 간 경로는 실행되지 않지만 코드는 유지한다. | [ADR 0079](adr/0079-multipod-background-row-claim-lease.md), [ADR 0080](adr/0080-multipod-shared-ratelimit-dualcap.md), [ADR 0088](adr/0088-ha-replicas-hpa-pdb.md) |
| R16 | Spring Boot 4.1.x 재시도 (#110) | ✅ **완료** — JWT serializer를 `jjwt-gson`으로 분리하고 Boot 4.1.0으로 전환했다. Jackson 3 전환이 JWT claim 역직렬화를 깨뜨리지 않도록 런타임 의존성과 인증 회귀 테스트를 유지한다. | `build.gradle`, 인증 테스트 |
