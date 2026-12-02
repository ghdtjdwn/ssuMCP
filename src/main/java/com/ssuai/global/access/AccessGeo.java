package com.ssuai.global.access;

import java.io.File;
import java.net.InetAddress;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.maxmind.db.CHMCache;
import com.maxmind.db.Reader;

/**
 * Coarse location of a client address from local DB-IP Lite files (ADR 0107): country, city,
 * city-centre coordinates and network operator. The raw address is looked up here and never stored.
 *
 * <p>Both files are optional. Without them every lookup is {@link Geo#NONE} and the service runs
 * normally. The files are memory-mapped (off-heap, shared page cache) and lookups are in-memory.
 * A changed file is picked up within an hour without a restart.
 */
@Component
public class AccessGeo {

    /** Location fields of one address; strings are {@code none} when unknown, coordinates null. */
    public record Geo(String country, String city, Double lat, Double lon, String org) {
        public static final Geo NONE = new Geo("none", "none", null, null, "none");
    }

    private static final Logger log = LoggerFactory.getLogger(AccessGeo.class);

    private final Db city;
    private final Db asn;

    public AccessGeo(
            @Value("${ssuai.access.geoip.city-db:}") String cityPath,
            @Value("${ssuai.access.geoip.asn-db:}") String asnPath) {
        this.city = new Db(cityPath);
        this.asn = new Db(asnPath);
        reload();
    }

    /** Location of a literal IP address; never resolves a host name. */
    public Geo lookup(InetAddress address) {
        Reader cityReader = city.reader;
        Reader asnReader = asn.reader;
        if (address == null || (cityReader == null && asnReader == null)) {
            return Geo.NONE;
        }
        String country = "none";
        String cityName = "none";
        Double lat = null;
        Double lon = null;
        String org = "none";
        try {
            Map<?, ?> record = cityReader == null ? null : cityReader.get(address, Map.class);
            if (record != null) {
                country = text(path(record, "country", "iso_code"), 2);
                cityName = text(path(record, "city", "names", "en"), 64);
                lat = coordinate(path(record, "location", "latitude"));
                lon = coordinate(path(record, "location", "longitude"));
            }
            Map<?, ?> network = asnReader == null ? null : asnReader.get(address, Map.class);
            if (network != null) {
                org = text(network.get("autonomous_system_organization"), 96);
            }
        } catch (Exception exception) {
            log.debug("geoip lookup failed: {}", exception.getClass().getSimpleName());
        }
        return new Geo(country, cityName, lat, lon, org);
    }

    /** Opens new or changed files. Runs hourly; the refresh script replaces files by atomic rename. */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1H")
    public void reload() {
        city.reload();
        asn.reload();
    }

    private static Object path(Map<?, ?> map, String... keys) {
        Object value = map;
        for (String key : keys) {
            if (!(value instanceof Map<?, ?> next)) {
                return null;
            }
            value = next.get(key);
        }
        return value;
    }

    /** DB text bounded and limited to printable characters, so it fits the column and the log line. */
    private static String text(Object value, int max) {
        if (!(value instanceof String raw) || raw.isBlank()) {
            return "none";
        }
        String cleaned = raw.strip().replaceAll("[\\p{Cntrl}\"\\\\]", "");
        return cleaned.isEmpty() ? "none" : cleaned.length() > max ? cleaned.substring(0, max) : cleaned;
    }

    /** City-centre coordinate rounded to 0.01 degree; the DB has nothing finer than a city anyway. */
    private static Double coordinate(Object value) {
        return value instanceof Number number ? Math.round(number.doubleValue() * 100) / 100.0 : null;
    }

    private static final class Db {
        private final String path;
        private volatile Reader reader;
        private long loadedModified = -1;

        Db(String path) {
            this.path = path == null ? "" : path.strip();
        }

        synchronized void reload() {
            if (path.isEmpty()) {
                return;
            }
            File file = new File(path);
            long modified = file.lastModified();
            if (modified == 0L) {
                if (loadedModified == -1) {
                    log.warn("geoip database not found; location fields stay empty: {}", file.getName());
                    loadedModified = 0;
                }
                return;
            }
            if (modified == loadedModified) {
                return;
            }
            try {
                // The previous reader is not closed: in-flight lookups may still use it, and its
                // mapping is released when it is garbage collected. The file was replaced by rename,
                // so the old mapping stays valid.
                reader = new Reader(file, new CHMCache());
                loadedModified = modified;
                log.info("geoip database loaded: {} ({})", file.getName(), reader.getMetadata().databaseType());
            } catch (Exception exception) {
                log.warn("geoip database unreadable; keeping the previous one: {} {}", file.getName(),
                        exception.getClass().getSimpleName());
            }
        }
    }
}
