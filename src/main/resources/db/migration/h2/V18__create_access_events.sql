-- H2 copy of postgresql/V18 for tests: plain indexes, no operator views.
-- Access events (ADR 0107): who, when, where and what action, kept 365 days by DataRetentionJob.
-- Identifiable (student id, name, major) and private to this database; the log line shipped off the
-- server carries only the pseudonymous user ref. Never stored: raw IP, tool arguments, query strings,
-- tokens, passwords, cookies, results or conversation content.

-- Student id the login confirmed for an MCP auth session, so later tool calls name the same person.
ALTER TABLE mcp_sessions ADD COLUMN student_id VARCHAR(16);

-- One row per signed-in request, MCP tool call, login, MCP session change and logout.
-- Column names follow the access-event contract (user ref column is user_ref: USER is reserved).
CREATE TABLE access_events (
    ts           TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    service      VARCHAR(16)  NOT NULL,
    type         VARCHAR(8)   NOT NULL,
    channel      VARCHAR(8)   NOT NULL,
    student_id   VARCHAR(16),
    name         VARCHAR(64),
    major        VARCHAR(128),
    user_ref     VARCHAR(18)  NOT NULL,
    session      VARCHAR(18)  NOT NULL,
    client       VARCHAR(32)  NOT NULL,
    provider     VARCHAR(16)  NOT NULL,
    action       VARCHAR(96)  NOT NULL,
    outcome      VARCHAR(8)   NOT NULL,
    status       VARCHAR(32)  NOT NULL,
    duration_ms  INTEGER      NOT NULL,
    ip_prefix    VARCHAR(24)  NOT NULL,
    geo_country  VARCHAR(4)   NOT NULL,
    geo_city     VARCHAR(64)  NOT NULL,
    geo_lat      REAL,
    geo_lon      REAL,
    net_org      VARCHAR(96)  NOT NULL,
    via          VARCHAR(8)   NOT NULL,
    ua           VARCHAR(64)  NOT NULL,
    rid          VARCHAR(64)  NOT NULL
);

CREATE INDEX idx_access_events_ts ON access_events (ts);
CREATE INDEX idx_access_events_student_ts ON access_events (student_id, ts);
CREATE INDEX idx_access_events_user_ts ON access_events (user_ref, ts);

-- Anonymous REST requests (public pages, crawlers, scanners) are counted per KST day, not stored per event.
CREATE TABLE access_anon_daily (
    kst_day      DATE         NOT NULL,
    service      VARCHAR(16)  NOT NULL,
    channel      VARCHAR(8)   NOT NULL,
    action       VARCHAR(96)  NOT NULL,
    outcome      VARCHAR(8)   NOT NULL,
    via          VARCHAR(8)   NOT NULL,
    client       VARCHAR(32)  NOT NULL,
    geo_country  VARCHAR(4)   NOT NULL,
    events       BIGINT       NOT NULL,
    CONSTRAINT pk_access_anon_daily
        PRIMARY KEY (kst_day, service, channel, action, outcome, via, client, geo_country)
);
