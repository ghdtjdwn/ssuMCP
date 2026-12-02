-- Access events (ADR 0107): who, when, where and what action, kept 365 days by DataRetentionJob.
-- Identifiable (student id, name, major) and private to this database; the log line shipped off the
-- server carries only the pseudonymous user ref. Never stored: raw IP, tool arguments, query strings,
-- tokens, passwords, cookies, results or conversation content.

-- Fail fast instead of queueing live traffic behind this ALTER if an old container holds a long
-- transaction on mcp_sessions during the deploy (Flyway runs this file in one transaction).
SET LOCAL lock_timeout = '5s';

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

-- Rows arrive in time order, so a BRIN index serves time ranges and the retention delete at a few KB.
CREATE INDEX idx_access_events_ts ON access_events USING brin (ts);
CREATE INDEX idx_access_events_student_ts ON access_events (student_id, ts) WHERE student_id IS NOT NULL;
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

-- Operator views (read with psql on the server; docs/security.md §4 has example queries).
CREATE VIEW access_daily_actives AS
SELECT (ts AT TIME ZONE 'Asia/Seoul')::date AS kst_day,
       service,
       count(DISTINCT student_id) AS people,
       count(DISTINCT session)    AS sessions,
       count(*)                   AS events
FROM access_events
GROUP BY 1, 2;

CREATE VIEW access_monthly_actives AS
SELECT date_trunc('month', ts AT TIME ZONE 'Asia/Seoul')::date AS kst_month,
       service,
       count(DISTINCT student_id) AS people,
       count(*)                   AS events
FROM access_events
GROUP BY 1, 2;

CREATE VIEW access_people AS
SELECT student_id,
       (array_agg(name ORDER BY ts DESC) FILTER (WHERE name IS NOT NULL))[1]   AS name,
       (array_agg(major ORDER BY ts DESC) FILTER (WHERE major IS NOT NULL))[1] AS major,
       min(user_ref)                                                          AS user_ref,
       min(ts)                                                                AS first_seen,
       max(ts)                                                                AS last_seen,
       count(DISTINCT (ts AT TIME ZONE 'Asia/Seoul')::date)                   AS active_days,
       count(*)                                                               AS events
FROM access_events
WHERE student_id IS NOT NULL
GROUP BY student_id;
