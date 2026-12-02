# ssuMCP

[![CI](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/ci.yml/badge.svg)](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/ci.yml)
[![Security](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/security.yml/badge.svg)](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/security.yml)
[![CodeQL](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/codeql.yml/badge.svg)](https://github.com/ghdtjdwn/ssuMCP/actions/workflows/codeql.yml)

[한국어](README.md) · **English**

A Spring Boot backend that exposes public and authenticated Soongsil University data through
58 MCP tools and REST APIs. Its main purpose is to let a student connect their own LLM client and use
their own u-SAINT, LMS, and library data. It owns the boundaries around university-system integrations,
per-user authentication state, action-specific consent, failure isolation, and production telemetry.
It is an unofficial project, not a university service.

[MCP endpoint](https://ssumcp.duckdns.org/mcp) ·
[Live web app](https://ssuai.vercel.app) ·
[Documentation map](docs/README.md)

## Role in the platform

| Service | Responsibility | Repository |
| --- | --- | --- |
| ssuAI | User interface, same-origin BFF, and SSE chat UX | [ghdtjdwn/ssuAI](https://github.com/ghdtjdwn/ssuAI) |
| ssuAgent | LangGraph routing, conversation state, and HITL orchestration | [ghdtjdwn/ssuAgent](https://github.com/ghdtjdwn/ssuAgent) |
| **ssuMCP** | **Campus domain logic, MCP/REST contracts, authentication, and state changes** | This repository |
| ssu-ai-service | Isolated Gemini embedding gateway (not called by ssuMCP's current request path) | [ghdtjdwn/ssu-ai-service](https://github.com/ghdtjdwn/ssu-ai-service) |

`ssuMCP` owns atomic domain tools and direct university-system integration. `ssuAgent` interprets
natural-language intent and composes tools, while `ssuAI` owns the UI and browser-session boundary.

## Connect

Register the endpoint in any client that supports remote MCP over Streamable HTTP.

```json
{
  "mcpServers": {
    "ssuMCP": {
      "url": "https://ssumcp.duckdns.org/mcp"
    }
  }
}
```

`/mcp` is POST-only, so opening it in a browser returns 400 or 404 by design. Two public endpoints
show at once that the server is up:

- [`/.well-known/mcp/server-card.json`](https://ssumcp.duckdns.org/.well-known/mcp/server-card.json) — names, input schemas, and auth notes for all 58 tools
- [`/api/meals/today`](https://ssumcp.duckdns.org/api/meals/today) — a REST read that goes through the same service layer

### Tool inventory — 21 public · 4 auth management · 33 private = 58

46 tools are read-only and 12 write or change state (`WRITE_TOOLS` in `McpServerConfig`): login and
logout, seat reservation/release/swap/waiting, and LMS export.

| Group | Tools | Examples |
| --- | --- | --- |
| Public (no login) | Cafeteria and dormitory menus, campus facilities, book search, seat catalog and per-floor seat counts, academic calendar, policy/graduation/scholarship source search, six notice tools | `get_today_meal`, `search_academic_policy_sources`, `get_library_seat_status` |
| Auth management | Per-provider login URL, session status, logout | `start_auth`, `get_auth_status`, `logout_all` |
| Private (u-SAINT · LMS · library login) | Timetable, grades, GPA simulation, graduation requirements, scholarships; LMS assignments, announcements, syllabus, dashboard, course-material text reading, material export; live seat lookup, recommendation, reservation, waiting, release | `get_my_grades`, `read_lms_material`, `prepare_reserve_library_seat`, `confirm_action` |

Private tools return `AUTH_REQUIRED` with a login URL when a session exists but the provider is not
signed in, and `NO_SESSION` when there is no session. Live seat lookup and recommendation
(`recommend_library_seats` and similar) also require a library login. Log in through the URL that
`start_auth` issues, and finish SAINT and LMS logins one at a time because the school SSO keeps one
return URL per browser session. Seat reservation/release/swap only run through the two-step
`prepare_* → confirm_action` flow, and LMS export through `prepare_lms_material_export` (or
`export_all_lms_materials`) → `confirm_lms_material_export`. Per-tool arguments, Claude Desktop and
Cursor setup, and the ChatGPT OAuth flow are in the
[MCP tools and authentication guide](docs/mcp-tools.md) (Korean).

### Use it from your own LLM client

1. Register the endpoint above in the client. For a local server, use `http://localhost:8080/mcp`.
2. The first time a private tool is called, the LLM gets a per-provider login URL (`SAINT`, `LMS`,
   `LIBRARY`) from `start_auth`. Finish the login in a browser, then repeat the original request.
   Enter school credentials only on that login page, never in the LLM conversation. A successful `SAINT`
   login also links `LMS` on a best-effort basis.
3. After login the LLM can:
   - u-SAINT: read the timetable, grades and GPA simulation, graduation requirements with policy
     evidence, and scholarships.
   - LMS: read your own courses' assignments (with descriptions), announcements, syllabus, and course
     material text (PDF, DOCX, PPTX, HWPX, and text-like formats) as text. Assignments, announcements, and
     syllabi are read through the Canvas web session obtained at LMS sign-in
     ([ADR 0106](docs/adr/0106-lms-canvas-web-session-login.md)). Material files can be exported as a ZIP
     after approval.
   - Library: look up and recommend live seats, reserve, release, swap, and wait. A reservation that has
     not been checked in is cancelled through release.
4. Seat reservation/release/swap and LMS export do not run before user approval (`confirm_*`). Registering
   a seat wait is itself consent to an automatic reservation.

Limits:

- Lecture video and audio are excluded from reading and export for copyright and terms-of-use reasons.
- An LMS login can expire after about two hours. Expiry returns `AUTH_REQUIRED`; log in again with
  `start_auth("LMS")`.
- Material, assignment, and announcement text has caps on file size, pages, characters, and extraction
  time, and LMS requests have per-user rate limits. Exceeding them returns responses such as
  `FILE_TOO_LARGE` or `RATE_LIMITED` (caps are `ssuai.lms.read.*`; listing and response caches are
  `ssuai.lms.cache.*`).
- A seat wait expires after at most 24 hours. A wait that loses its seat looks for another, never picks a
  closed reading room, and accepts at most three library refusals
  ([ADR 0108](docs/adr/0108-wait-keeps-looking-and-closed-rooms.md)).
- Dormitory menus are unavailable in production (see Scope and limitations).

| Authenticated graduation check | Library reservation after approval |
| --- | --- |
| ![ChatGPT uses ssuMCP to explain remaining graduation requirements](docs/assets/chatgpt-graduation-guidance.png) | ![ChatGPT completes an approved library-seat reservation through ssuMCP](docs/assets/chatgpt-library-seat-reservation.png) |

<details>
<summary>LMS export session</summary>

Personal values and active seat identifiers are de-identified in the public images. These captures
show successful sessions, not a guarantee that every external university system is always available.

| LMS export prepared | ZIP downloaded through a short-lived link |
| --- | --- |
| ![ChatGPT prepares an LMS material export](docs/assets/chatgpt-lms-export-ready.png) | ![The exported LMS archive is downloaded in a browser](docs/assets/chatgpt-lms-download.png) |

</details>

### Self-host

With Java 21 or newer, a single JAR from the [GitHub Release](https://github.com/ghdtjdwn/ssuMCP/releases/latest)
serves `http://localhost:8080/mcp`. The default profile uses deterministic mock connectors, so use the
remote endpoint above when you need real data. It has the same Redis prerequisite as the local run below.

```bash
curl -LO https://github.com/ghdtjdwn/ssuMCP/releases/download/v0.2.0/ssuMCP-0.2.0.jar
java -jar ssuMCP-0.2.0.jar
# Without a local Redis
SSUAI_LIBRARY_REDIS_ENABLED=false java -jar ssuMCP-0.2.0.jar
```

The Release 0.2.0 JAR has 52 tools. Tools added since (58 in total, including the LMS material,
assignment, announcement, and syllabus readers) run from main with `./gradlew bootRun` or on the remote
endpoint above.

With Java installed, the npm launcher [`ssumcp`](https://www.npmjs.com/package/ssumcp) fetches and runs the
same JAR. It caches the Release JAR matching its own version under `~/.ssumcp/` (0.2.0, published through
GitHub Actions Trusted Publishing).

```bash
npx ssumcp@0.2.0
SSUAI_LIBRARY_REDIS_ENABLED=false npx ssumcp@0.2.0   # without a local Redis
```

## Architecture

![ssuMCP service and production architecture showing the shared service layer, state stores, university connectors, and the image build and single-VM Compose rollout path](docs/assets/architecture.svg)

REST controllers and MCP `@Tool` adapters call the same service layer. Every external university
system sits behind a `*Connector` interface. The default profile uses deterministic mocks for
offline development, while the production profile refuses to start unless every connector resolves
to a real, rusaint, or LLM implementation. See the [architecture document](docs/architecture.md) for
the full runtime, data, and deployment boundaries.

### Core request path

```text
ssuAI REST/BFF or MCP client
  → REST Controller / MCP Tool adapter
  → shared Service layer
  → PostgreSQL · Redis/Redisson
  → u-SAINT · LMS · library · university website connectors
```

- Public reads are anonymous; private reads require an OAuth subject or an owned MCP session. REST
  `/api/chat` requires a signed-in user.
- Seat reservations, swaps, and returns use `prepare_* → confirm_action`, and LMS exports use
  `prepare_*`/`export_all_lms_materials` → `confirm_lms_material_export`, so they do not execute
  before explicit approval. `wait_for_library_seat` treats registration itself as consent
  to an automatic reservation; `cancel_library_wait` immediately performs the explicitly requested
  wait cancellation.
- Reservation intents use PostgreSQL row locks and claim leases as the consistency boundary;
  per-seat Redisson locks reduce duplicate upstream writes.
- Cancel and swap claims and terminal outcomes commit independently from the provider fence. After
  a process loss, current-charge reconciliation converges to success, a safe retry, compensation,
  or an explicit partial failure.
- Redis provides caching, shared rate limiting, and leader coordination with explicit fail-open or
  fail-closed behavior at each boundary. Kafka is an optional feature (`ssuai.kafka.enabled` and
  `ssuai.kafka.intent-bus.enabled`, both off by default) and is not used in production; without it,
  reservation-status fan-out uses a Redisson topic.
- Usage metrics for MCP tool calls and university-system calls, the login funnel, and user counts
  (`mcp.tool.calls`, `mcp.tool.results`, `connector.calls`, `connector.results`) are recorded regardless of
  Kafka settings, and the per-call audit log does not need Kafka either
  ([ADR 0104](docs/adr/0104-usage-metrics-without-kafka.md)).
- Access records: each signed-in REST request, MCP tool call, sign-in, MCP session change, and sign-out
  leaves one record.
  - Rows with the student id, name, and major stay in this service's PostgreSQL for one year.
  - The log line that leaves the server carries only a pseudonymous ref.
  - The raw IP is stored nowhere; only country, city, network operator, and a truncated prefix are kept
    ([ADR 0107](docs/adr/0107-access-events.md)).
  - The privacy notice shown to users is at [ssuai.vercel.app/privacy](https://ssuai.vercel.app/privacy)
    (Korean).

## Engineering evidence

| Problem | Implementation and verification |
| --- | --- |
| Drift between runtime tools and the static server card | [58-tool inventory/schema parity test](src/test/java/com/ssuai/domain/mcp/config/McpToolContractInventoryTests.java) · [live tool audit](docs/audits/2026-07-14-live-tool-hardening.md) |
| Cross-user session confusion or unapproved writes | [authoritative session resolution](docs/adr/0098-authoritative-mcp-session-resolution.md) · [scoped confirm contract](docs/adr/0086-confirm-action-async-and-scoped-supersede.md) |
| External API latency, 429s, and concurrent reservations | [failure scenarios](docs/failure-scenarios.md) · [reservation concurrency integration test](src/test/java/com/ssuai/domain/library/reservation/intent/LibraryReservationIntentConcurrencyIT.java) |
| Process loss after an upstream write | Durable action phases and current-charge reconciliation — [ADR 0099](docs/adr/0099-crash-reconciled-library-actions.md) |
| Traceable retrieval under embedding failure | Lexical + embedding RRF, source metadata, and lexical fallback — [ADR 0020](docs/adr/0020-academic-policy-hybrid-rag.md) |
| Deployment of an unverified image | Multi-arch image publication runs after the test/JaCoCo gate, and the server-side timer swaps the image only after a public URL check, rolling back on failure — [CI workflow](.github/workflows/ci.yml) · [deployment runbook](deploy/README.md) |
| Safe course-material text extraction | PDF size, page, and heap-estimate caps with operator switches — [ADR 0103](docs/adr/0103-lms-material-text-read.md) · per-user listing cache and LMS request limiter — [ADR 0105](docs/adr/0105-lms-coursework-read-and-listing-cache.md) |
| Reproducing and preventing operational failures | [Troubleshooting highlights](docs/troubleshooting-highlights.md) · [load experiment](docs/performance/library-agent-load-test.md) |

The main stack is Java 21, Spring Boot 4.2, Spring AI, PostgreSQL, Redis/Redisson, Resilience4j,
Testcontainers, Docker Compose, GitHub Actions, and GHCR. Kafka support remains in the code as an
optional feature. The u-SAINT connector calls the Rust library rusaint through a uniffi-generated Kotlin
binding.

Since 2026-10-15 production runs on Docker Compose and Caddy on a single VM
([ADR 0101](docs/adr/0101-single-vm-docker-compose-timer-pull.md)).
- Grafana Alloy on the same VM ships Prometheus-format metrics and JSON logs to Grafana Cloud.
- What is measured: tool and university-system call counts, outcomes and latency, the login funnel,
  user counts, JVM and HTTP metrics, and access-record lines.
- The former k3s/ArgoCD/Helm definitions and the self-hosted Prometheus, Loki, and Tempo stack were not
  carried over; they remain under [`deploy/archive/k3s/`](deploy/archive/k3s/README.md) for reference
  only.

## Local development and verification

The default profile uses mock connectors, so no university account or external network is required.
Seat-event fan-out and scheduler locks do use Redis, so with default settings the server expects a
Redis at `localhost:6379`.

```bash
git clone https://github.com/ghdtjdwn/ssuMCP.git
cd ssuMCP

# (a) Start the same Redis 8 line production uses, then run
docker run -d --name ssumcp-redis -p 6379:6379 redis:8-alpine
./gradlew bootRun

# (b) Quick look without Redis — seat SSE fan-out and distributed locks fall back to in-process/noop
SSUAI_LIBRARY_REDIS_ENABLED=false ./gradlew bootRun
```

After startup:

```text
http://localhost:8080/actuator/health      "status":"UP"
http://localhost:8080/swagger-ui/index.html REST documentation
http://localhost:8080/mcp                   MCP Streamable HTTP (POST only)
```

With Docker available, the suite also runs Testcontainers integration tests against PostgreSQL and
Redis. A locally skipped container test is not reported as a pass; GitHub Actions with Docker is the
authoritative gate.

```bash
./gradlew test
./gradlew test jacocoTestReport jacocoTestCoverageVerification
./gradlew build
```

See [`.env.example`](.env.example) and the [deployment runbook](deploy/README.md) for real connectors
and operations. Production Actuator endpoints exist only on the container-internal management port;
`/actuator/*` on the public host returns 404. Never commit real credentials. Contribution steps are in
[CONTRIBUTING](.github/CONTRIBUTING.md) (Korean).

## Documentation

- [Documentation map](docs/README.md)
- [MCP tools and authentication contract](docs/mcp-tools.md) (Korean)
- [Security, sessions, and write consistency](docs/security-consistency.md) (Korean)
- [Architecture decision records](docs/adr/) (Korean)
- [Operational troubleshooting highlights](docs/troubleshooting-highlights.md) (Korean)

## Scope and limitations

- This is an unofficial project. Changes to university pages or private APIs may temporarily break
  a connector.
- Dormitory menus (`get_dorm_weekly_meal`, `GET /api/dorm/meals/this-week`) do not work in production
  right now. The dormitory site answers requests from cloud-provider networks with a placeholder page
  instead of the menu, so the server reports `SOURCE_ACCESS_BLOCKED` (HTTP 503) with a notice. The connector and
  parser work from other networks, including local runs.
- Private tools require a valid university account and authentication for the relevant provider.
  Provider session tokens are stored AES-GCM encrypted and never surface in tool responses or logs.
- The public endpoint is project infrastructure on a single VM (Docker Compose, one instance) and
  provides no commercial SLA. It can be unavailable for 1–2 minutes while an image is swapped, and MCP
  request rate and concurrent requests are capped per IP.

## License

[MIT](LICENSE)
