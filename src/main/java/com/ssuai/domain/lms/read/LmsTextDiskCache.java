package com.ssuai.domain.lms.read;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Per-owner, short-lived disk cache of extracted material text, so paging through one document
 * neither re-downloads nor re-parses it. Entry names are SHA-256(owner, contentId): an entry is
 * only ever found by the same LMS credential that was authorised to create it, and nothing is
 * shared across users (ADR 0103). The directory is wiped on start-up; entries expire after the
 * TTL and the least recently read are evicted past the entry/byte caps.
 */
@Component
public class LmsTextDiskCache {

    /** Cached document metadata; {@code pageStarts} are char offsets of each page marker. */
    public record CachedMaterial(
            String contentId,
            long courseId,
            String courseName,
            String weekTitle,
            String title,
            String fileName,
            String format,
            String pageUnit,
            List<Long> pageStarts,
            long totalChars,
            boolean textAvailable) {}

    /** {@code startsInsideSurrogatePair}: the offset falls between the two halves of one character. */
    public record CachedPage(CachedMaterial material, String text, boolean startsInsideSurrogatePair) {}

    private static final Pattern OWN_FILE = Pattern.compile("[0-9a-f]{64}\\.(json|txt)|work-.*\\.tmp");

    private final LmsMaterialReadProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Path directory;

    @Autowired
    public LmsTextDiskCache(LmsMaterialReadProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, Clock.systemUTC());
    }

    LmsTextDiskCache(LmsMaterialReadProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.directory = Path.of(properties.getCacheDir());
        initialise();
    }

    private void initialise() {
        try {
            if (Files.isDirectory(directory)) {
                try (Stream<Path> files = Files.list(directory)) {
                    // Only names this cache creates, so a misconfigured directory is never wiped.
                    for (Path file : files.toList()) {
                        if (OWN_FILE.matcher(file.getFileName().toString()).matches()) {
                            Files.deleteIfExists(file);
                        }
                    }
                }
            } else if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(directory);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("LMS text cache directory is not usable", exception);
        }
    }

    /** A fresh owner-only work file in the cache directory (same filesystem for atomic moves). */
    Path newWorkFile() throws IOException {
        return Files.createTempFile(directory, "work-", ".tmp");
    }

    synchronized Optional<CachedPage> read(String owner, String contentId, long offset, int maxChars) {
        String key = key(owner, contentId);
        Path meta = directory.resolve(key + ".json");
        Path text = directory.resolve(key + ".txt");
        try {
            if (!Files.exists(meta) || !Files.exists(text) || expired(text)) {
                delete(key);
                return Optional.empty();
            }
            CachedMaterial material = objectMapper.readValue(meta.toFile(), CachedMaterial.class);
            Files.setLastModifiedTime(meta, FileTime.from(clock.instant()));
            return Optional.of(slice(material, text, offset, maxChars));
        } catch (NoSuchFileException evicted) {
            return Optional.empty();
        } catch (IOException exception) {
            delete(key);
            return Optional.empty();
        }
    }

    synchronized void put(String owner, CachedMaterial material, Path textWorkFile) throws IOException {
        String key = key(owner, material.contentId());
        Path metaWork = newWorkFile();
        try {
            objectMapper.writeValue(metaWork.toFile(), material);
            Files.move(textWorkFile, directory.resolve(key + ".txt"),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.move(metaWork, directory.resolve(key + ".json"),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(metaWork);
        }
        evictOverCapacity();
    }

    /** Removes expired entries; complements eviction on write. */
    @Scheduled(fixedDelayString = "${ssuai.lms.read.cache-sweep-interval:PT5M}")
    public synchronized void sweep() {
        for (Path meta : metaFiles()) {
            String key = keyOf(meta);
            Path text = directory.resolve(key + ".txt");
            try {
                if (!Files.exists(text) || expired(text)) {
                    delete(key);
                }
            } catch (IOException exception) {
                delete(key);
            }
        }
    }

    private void evictOverCapacity() throws IOException {
        List<Path> metas = new ArrayList<>(metaFiles());
        metas.sort(Comparator.comparing(LmsTextDiskCache::lastModifiedOrEpoch));
        long bytes = 0;
        for (Path meta : metas) {
            bytes += sizeOrZero(meta) + sizeOrZero(directory.resolve(keyOf(meta) + ".txt"));
        }
        int entries = metas.size();
        for (Path oldest : metas) {
            if (entries <= properties.getCacheMaxEntries() && bytes <= properties.getCacheMaxBytes()) {
                break;
            }
            String key = keyOf(oldest);
            bytes -= sizeOrZero(oldest) + sizeOrZero(directory.resolve(key + ".txt"));
            delete(key);
            entries--;
        }
    }

    private boolean expired(Path text) throws IOException {
        return Files.getLastModifiedTime(text).toInstant()
                .plus(properties.getCacheTtl())
                .isBefore(clock.instant());
    }

    /** Reads {@code maxChars} characters starting at character {@code offset}. */
    private static CachedPage slice(CachedMaterial material, Path text, long offset, int maxChars) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(text, StandardCharsets.UTF_8)) {
            long remaining = Math.max(0, offset - 1);
            while (remaining > 0) {
                long skipped = reader.skip(remaining);
                if (skipped <= 0) {
                    return new CachedPage(material, "", false);
                }
                remaining -= skipped;
            }
            int previous = offset > 0 ? reader.read() : -1;
            char[] buffer = new char[maxChars];
            int filled = 0;
            while (filled < maxChars) {
                int read = reader.read(buffer, filled, maxChars - filled);
                if (read < 0) {
                    break;
                }
                filled += read;
            }
            boolean split = previous >= 0 && Character.isHighSurrogate((char) previous)
                    && filled > 0 && Character.isLowSurrogate(buffer[0]);
            return new CachedPage(material, new String(buffer, 0, filled), split);
        }
    }

    private List<Path> metaFiles() {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> {
                String name = path.getFileName().toString();
                return name.endsWith(".json") && OWN_FILE.matcher(name).matches();
            }).toList();
        } catch (IOException exception) {
            return List.of();
        }
    }

    private void delete(String key) {
        try {
            Files.deleteIfExists(directory.resolve(key + ".json"));
            Files.deleteIfExists(directory.resolve(key + ".txt"));
        } catch (IOException ignored) {
            // A later sweep or the next start-up wipe retries.
        }
    }

    private static String keyOf(Path meta) {
        String name = meta.getFileName().toString();
        return name.substring(0, name.length() - ".json".length());
    }

    private static FileTime lastModifiedOrEpoch(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException exception) {
            return FileTime.fromMillis(0);
        }
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException exception) {
            return 0;
        }
    }

    static String key(String owner, String contentId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(owner.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(contentId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
