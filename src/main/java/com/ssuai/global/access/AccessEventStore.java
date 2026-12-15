package com.ssuai.global.access;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Writes access events to the private {@code access_events} table off the request thread (ADR 0107).
 *
 * <p>{@link #offer} never blocks and never throws: a full queue or a failed insert drops events and
 * counts them in {@code access_events_dropped_total{reason}}. One writer thread inserts in batches every
 * second. Anonymous REST requests are not stored per event; they are counted per KST day in
 * {@code access_anon_daily}, so crawlers and scanners cannot grow the table.
 */
@Component
public class AccessEventStore {

    static final int BATCH = 500;
    private static final int DELETE_BATCH = 10_000;
    private static final int ANON_KEYS_MAX = 20_000;
    private static final int PROFILE_CACHE = 2048;
    private static final long PROFILE_TTL_MILLIS = 10 * 60_000L;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final Logger log = LoggerFactory.getLogger(AccessEventStore.class);

    private static final String INSERT = "insert into access_events (ts, service, type, channel, student_id, name,"
            + " major, user_ref, session, client, provider, action, outcome, status, duration_ms, ip_prefix,"
            + " geo_country, geo_city, geo_lat, geo_lon, net_org, via, ua, rid)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String ANON_KEY = "kst_day = ? and service = ? and channel = ? and action = ? and outcome = ?"
            + " and via = ? and client = ? and geo_country = ?";

    private record AnonKey(LocalDate day, String service, String channel, String action, String outcome, String via,
            String client, String country) {
    }

    private record Profile(String name, String major, long expiresAt) {
    }

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final BlockingQueue<AccessEvent> queue;
    private final Map<AnonKey, LongAdder> anon = new ConcurrentHashMap<>();
    private final Map<String, Profile> profiles = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Profile> eldest) {
            return size() > PROFILE_CACHE;
        }
    };
    private final Counter stored;
    private final Counter droppedQueue;
    private final Counter droppedDb;
    private final Counter droppedAnon;
    private ScheduledExecutorService writer;

    public AccessEventStore(
            JdbcTemplate jdbc,
            MeterRegistry registry,
            @Value("${ssuai.access.store.enabled:true}") boolean enabled,
            @Value("${ssuai.access.store.queue-capacity:20000}") int queueCapacity) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, queueCapacity));
        this.stored = registry.counter("access.events.stored");
        this.droppedQueue = registry.counter("access.events.dropped", "reason", "queue_full");
        this.droppedDb = registry.counter("access.events.dropped", "reason", "db_error");
        this.droppedAnon = registry.counter("access.events.dropped", "reason", "anon_keys_full");
    }

    @PostConstruct
    void start() {
        if (!enabled) {
            return;
        }
        writer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "access-event-writer");
            thread.setDaemon(true);
            return thread;
        });
        writer.scheduleWithFixedDelay(this::flushEvents, 1, 1, TimeUnit.SECONDS);
        writer.scheduleWithFixedDelay(this::flushAnonymous, 60, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (writer == null) {
            return;
        }
        writer.shutdown();
        writer.awaitTermination(5, TimeUnit.SECONDS);
        flushEvents();
        flushAnonymous();
    }

    /** Queues an event; never blocks the caller. */
    public void offer(AccessEvent event) {
        if (!enabled) {
            return;
        }
        if (event.studentId() == null && "request".equals(event.type())) {
            AnonKey key = new AnonKey(LocalDate.ofInstant(event.ts(), KST), event.service(), event.channel(),
                    event.action(), event.outcome(), event.via(), event.client(), event.geo().country());
            LongAdder count = anon.get(key);
            if (count == null) {
                if (anon.size() >= ANON_KEYS_MAX) {
                    droppedAnon.increment();
                    return;
                }
                count = anon.computeIfAbsent(key, ignored -> new LongAdder());
            }
            count.increment();
            return;
        }
        if (!queue.offer(event)) {
            droppedQueue.increment();
        }
    }

    /**
     * Drains the queue in batches. Package-private so tests can flush without waiting.
     * Synchronized so a caller returns only after a batch the writer thread already took is stored.
     */
    synchronized void flushEvents() {
        List<AccessEvent> batch = new ArrayList<>(BATCH);
        while (queue.drainTo(batch, BATCH) > 0) {
            try {
                List<AccessEvent> rows = withProfiles(batch);
                jdbc.batchUpdate(INSERT, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement statement, int index) throws SQLException {
                        bind(statement, rows.get(index));
                    }

                    @Override
                    public int getBatchSize() {
                        return rows.size();
                    }
                });
                stored.increment(rows.size());
            } catch (RuntimeException exception) {
                droppedDb.increment(batch.size());
                log.warn("access events not stored: count={} error={}", batch.size(),
                        exception.getClass().getSimpleName());
            }
            batch.clear();
        }
    }

    /** Adds the daily anonymous counts. Package-private so tests can flush without waiting. */
    void flushAnonymous() {
        for (Map.Entry<AnonKey, LongAdder> entry : anon.entrySet()) {
            AnonKey key = entry.getKey();
            long count = entry.getValue().sumThenReset();
            if (count == 0) {
                // shortcut: an increment racing this remove is lost; at most a count of one per key per minute.
                anon.remove(key, entry.getValue());
                continue;
            }
            Object[] where = {key.day(), key.service(), key.channel(), key.action(), key.outcome(), key.via(),
                    key.client(), key.country()};
            try {
                Object[] update = new Object[where.length + 1];
                update[0] = count;
                System.arraycopy(where, 0, update, 1, where.length);
                if (jdbc.update("update access_anon_daily set events = events + ? where " + ANON_KEY, update) == 0) {
                    Object[] insert = new Object[where.length + 1];
                    System.arraycopy(where, 0, insert, 0, where.length);
                    insert[where.length] = count;
                    jdbc.update("insert into access_anon_daily (kst_day, service, channel, action, outcome, via,"
                            + " client, geo_country, events) values (?, ?, ?, ?, ?, ?, ?, ?, ?)", insert);
                }
            } catch (RuntimeException exception) {
                droppedDb.increment(count);
                log.warn("anonymous access counts not stored: {}", exception.getClass().getSimpleName());
            }
        }
    }

    /** Deletes events and daily counts older than the cutoff (DataRetentionJob), events in bounded batches. */
    public int deleteBefore(Instant cutoff) {
        Timestamp before = Timestamp.from(cutoff);
        int events = 0;
        int deleted;
        do {
            // About DELETE_BATCH rows per statement (rows sharing a deleted ts go together), so a long
            // backlog after downtime never becomes one huge delete.
            deleted = jdbc.update("delete from access_events where ts in"
                    + " (select ts from access_events where ts < ? limit " + DELETE_BATCH + ")", before);
            events += deleted;
        } while (deleted > 0);
        int days = jdbc.update("delete from access_anon_daily where kst_day < ?", LocalDate.ofInstant(cutoff, KST));
        return events + days;
    }

    /**
     * Fills name and major for signed-in events: the login profile in the batch, else the students
     * table, else the latest stored event of that student. Runs on the writer thread only.
     */
    private List<AccessEvent> withProfiles(List<AccessEvent> batch) {
        long now = System.currentTimeMillis();
        Map<String, Profile> known = new HashMap<>();
        synchronized (profiles) {
            for (AccessEvent event : batch) {
                if (event.studentId() != null && event.name() != null) {
                    profiles.put(event.studentId(), new Profile(event.name(), event.major(), now + PROFILE_TTL_MILLIS));
                } else if (event.studentId() != null && "login".equals(event.type())) {
                    // A login may have just written the students row: drop a cached "unknown".
                    profiles.remove(event.studentId());
                }
            }
            for (AccessEvent event : batch) {
                Profile hit = event.studentId() == null ? null : profiles.get(event.studentId());
                if (hit != null && hit.expiresAt() > now) {
                    known.put(event.studentId(), hit);
                }
            }
        }
        List<String> missing = batch.stream().map(AccessEvent::studentId)
                .filter(id -> id != null && !known.containsKey(id)).distinct().toList();
        if (!missing.isEmpty()) {
            String marks = String.join(", ", Collections.nCopies(missing.size(), "?"));
            jdbc.query("select student_id, name, major from students where student_id in (" + marks + ")",
                    row -> {
                        known.put(row.getString(1), new Profile(row.getString(2), row.getString(3),
                                now + PROFILE_TTL_MILLIS));
                    }, missing.toArray());
            for (String id : missing) {
                if (!known.containsKey(id)) {
                    List<Profile> last = jdbc.query("select name, major from access_events where student_id = ?"
                                    + " and name is not null order by ts desc limit 1",
                            (row, n) -> new Profile(row.getString(1), row.getString(2), now + PROFILE_TTL_MILLIS), id);
                    known.put(id, last.isEmpty() ? new Profile(null, null, now + PROFILE_TTL_MILLIS) : last.get(0));
                }
            }
            synchronized (profiles) {
                // Unknown names are cached too, so an LMS-only user is not looked up every second;
                // a login event for that student drops the entry (above).
                missing.forEach(id -> profiles.put(id, known.get(id)));
            }
        }
        List<AccessEvent> rows = new ArrayList<>(batch.size());
        for (AccessEvent event : batch) {
            Profile profile = event.studentId() == null || event.name() != null ? null : known.get(event.studentId());
            rows.add(profile == null ? event : event.withProfile(bound(profile.name(), 64), bound(profile.major(), 128)));
        }
        return rows;
    }

    private static String bound(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static void bind(PreparedStatement statement, AccessEvent event) throws SQLException {
        statement.setTimestamp(1, Timestamp.from(event.ts()));
        statement.setString(2, event.service());
        statement.setString(3, event.type());
        statement.setString(4, event.channel());
        statement.setString(5, event.studentId());
        statement.setString(6, event.name());
        statement.setString(7, event.major());
        statement.setString(8, event.userRef());
        statement.setString(9, event.session());
        statement.setString(10, event.client());
        statement.setString(11, event.provider());
        statement.setString(12, event.action());
        statement.setString(13, event.outcome());
        statement.setString(14, event.status());
        statement.setInt(15, event.durationMs());
        statement.setString(16, event.ipPrefix());
        statement.setString(17, event.geo().country());
        statement.setString(18, event.geo().city());
        setDouble(statement, 19, event.geo().lat());
        setDouble(statement, 20, event.geo().lon());
        statement.setString(21, event.geo().org());
        statement.setString(22, event.via());
        statement.setString(23, event.ua());
        statement.setString(24, event.rid());
    }

    private static void setDouble(PreparedStatement statement, int index, Double value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.REAL);
        } else {
            statement.setFloat(index, value.floatValue());
        }
    }
}
