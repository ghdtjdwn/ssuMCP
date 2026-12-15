# Server Documentation Map

`ssuMCP/docs/` is the source of truth for the Spring Boot REST/MCP server.

## Active Documents

| Document | Purpose |
| --- | --- |
| [architecture.md](architecture.md) | Current runtime boundaries and package responsibilities |
| [mcp-tools.md](mcp-tools.md) | Tool inventory, auth flow, client setup, and official-source academic policy tools |
| [security.md](security.md) | Data classification, secret handling, and action policy |
| [playmcp-runtime.md](playmcp-runtime.md) | Bounded external MCP tool profile, data boundary, and deployment settings |
| [../deploy/README.md](../deploy/README.md) | Production deployment runbook: single-VM Docker Compose, GHCR `sha-<commit>` images, 15-minute pull timer, public health signals |
| [adr/0101-single-vm-docker-compose-timer-pull.md](adr/0101-single-vm-docker-compose-timer-pull.md) | 2026-10-15 move from k3s/ArgoCD to one VM with Docker Compose and timer-based image pull; supersedes ADR 0008 |
| [runbooks/node-capacity.md](runbooks/node-capacity.md) | Historical (k3s node retired 2026-10-15): disk emergency cleanup and boot volume expansion runbook |
| [troubleshooting-highlights.md](troubleshooting-highlights.md) | Incident and design-correction log, including the 2026-06-06 academic policy RAG refresh decision |
| [troubleshooting/lms-material-metadata-regression.md](troubleshooting/lms-material-metadata-regression.md) | Fixture-reproduced LMS listing/export regression in optional Commons metadata parsing; production cause pending verification |
| [troubleshooting/lms-general-attachment-export.md](troubleshooting/lms-general-attachment-export.md) | Production A/B isolation and fail-soft archive handling for general LMS attachments |
| [troubleshooting/mcp-web-session-credential-copy.md](troubleshooting/mcp-web-session-credential-copy.md) | Production web-session 500 and false provider-link state caused by a missing persistent-copy transaction boundary |
| [audits/2026-07-14-live-tool-hardening.md](audits/2026-07-14-live-tool-hardening.md) | 52-tool live-audit remediation record: scope, fixed contracts, regression evidence, limits, and safe smoke checklist |
| [adr/0099-crash-reconciled-library-actions.md](adr/0099-crash-reconciled-library-actions.md) | Durable MCP action phases and read-after-write reconciliation after process loss |
| [adr/0100-production-security-boundaries.md](adr/0100-production-security-boundaries.md) | Refresh revocation, MCP throttling, internal management port, and mock-free prod startup |
| [adr/0102-spring-ai-2-mcp-sdk-2-migration.md](adr/0102-spring-ai-2-mcp-sdk-2-migration.md) | Spring AI 2.1 / MCP SDK 2.2 migration: public-API tool registration, SDK input validation off, unchanged tool contract |
| [adr/0103-lms-material-text-read.md](adr/0103-lms-material-text-read.md) | `read_lms_material`: owner-checked LMS material text with paging, bounded extraction (size, pages, chars, time, 2 slots), per-owner disk cache, no video/audio; M3 measurements |
| [adr/0104-usage-metrics-without-kafka.md](adr/0104-usage-metrics-without-kafka.md) | Usage metrics independent of Kafka: low-label latency timers plus detailed counters for MCP tools and school connectors, login funnel, user gauges, closed label sets, series budget; per-call audit log without Kafka |
| [adr/0107-access-events.md](adr/0107-access-events.md) | Access records (who, when, from where, what): identifiable rows kept 365 days in the service DB, pseudonymous log lines for Grafana; location resolved in-app, raw IP never stored |
| [adr/0108-wait-keeps-looking-and-closed-rooms.md](adr/0108-wait-keeps-looking-and-closed-rooms.md) | A seat wait that loses its seat keeps looking, with at most three library refusals per wait; a room refusing as out of hours is skipped for the day; rooms the public list marks closed are not chosen; a finished reservation intent states the next action |
| [adr/0109-prod-log-fixes-burst-reads-callbacks-gateways.md](adr/0109-prod-log-fixes-burst-reads-callbacks-gateways.md) | Fixes from a week of production logs: one user's parallel material reads queue instead of failing BUSY, a repeated login callback shows how the one use of its state ended, MCP access events name the client, and /mcp per-IP limits fit shared gateways |
| [adr/0110-launch-load-saint-db-connection-and-caches.md](adr/0110-launch-load-saint-db-connection-and-caches.md) | Before more users: no DB transaction is held across a u-SAINT call (it pinned a pooled connection for 10 to 50 seconds), grades/chapel/graduation/scholarships cached per session for 10 minutes, a bound on concurrent u-SAINT calls, the dorm meal cached per week, a cap on seat event streams |
| [adr/0105-lms-coursework-read-and-listing-cache.md](adr/0105-lms-coursework-read-and-listing-cache.md) | LMS assignments/announcements/syllabus as text (Canvas REST, owner-checked, attachments listed only), per-user listing cache with login-generation keys, per-user/global upstream limiter; M1 production check |
| [adr/0106-lms-canvas-web-session-login.md](adr/0106-lms-canvas-web-session-login.md) | Canvas web session at LMS login (page-decrypted Canvas password posted once to `/login/canvas`): exact target checks, byte-array confinement, fallback to the LearningX-only login, GET-only `/api/v1` use, expiry capped at the LearningX token, `lms.canvas.session` outcomes |
| [security-consistency.md](security-consistency.md) | Session ownership, `prepare_* → confirm_action` write contract, and consistency boundaries |
| [security-followups.md](security-followups.md) | Decision log for post-audit security follow-ups (adopted, rejected, superseded) |
| [failure-scenarios.md](failure-scenarios.md) | Upstream latency, 429, and concurrent-reservation failure modes with the mitigations in place |
| [troubleshooting/cafeteria-connector.md](troubleshooting/cafeteria-connector.md) | Cafeteria connector parsing/availability troubleshooting record |
| [troubleshooting/mcp-sse-concurrency-saturation.md](troubleshooting/mcp-sse-concurrency-saturation.md) | MCP SSE concurrency saturation diagnosis and remediation |

### Performance

| Document | Purpose |
| --- | --- |
| [performance/library-agent-load-test.md](performance/library-agent-load-test.md) | Library agent load experiment: setup, observed numbers, and limits |
| [performance/toolcall-event-pipeline.md](performance/toolcall-event-pipeline.md) | MCP tool-call event pipeline throughput and drop analysis |

### Lab validation

| Document | Purpose |
| --- | --- |
| [cilium-fqdn-egress/RESULTS.md](cilium-fqdn-egress/RESULTS.md) | Cilium FQDN egress policy lab results (not applied to production; see security-followups R1) |

## Historical Records

`adr/` and troubleshooting notes
record decisions made before or during the repository split. They may mention
the former monorepo `backend/` and `frontend/` paths, or the superseded SSE
transport. Current commands use the `ssuMCP` repository root and current MCP
transport is Streamable HTTP `/mcp`.

ADR numbering has gaps on purpose: ADR 0006 and 0009 were written on the ssuAI side before the
monorepo split (0009 is the OpenAI-compatible REST chat path that ADR 0010/0011 cite), and 0082 was
never assigned. `TROUBLESHOOTING.md` at the repository root is intentionally untracked
(`.gitignore`): it is the raw debugging log that may contain personal identifiers; the public summary
is [troubleshooting-highlights.md](troubleshooting-highlights.md).

Product vision, frontend decisions, and completed task specs are maintained in
the separate [ssuAI documentation](https://github.com/ghdtjdwn/ssuAI/tree/main/docs).

## Verification ownership

The executable inventory is `McpToolContractInventoryTests`: it requires all 58 registered
tools to declare authentication, inputs, empty/error behavior, owner scope, side effects,
idempotency, and response-size behavior. `McpSelfDogfoodTests` exercises the private-tool
surface through MCP HTTP, including explicit-session isolation. Documentation describes the
contract; these tests are the release gate for drift.
