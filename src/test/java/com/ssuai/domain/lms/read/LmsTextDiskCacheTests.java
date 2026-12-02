package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.lms.read.LmsTextDiskCache.CachedMaterial;

class LmsTextDiskCacheTests {

    @TempDir
    Path dir;

    private final LmsMaterialReadProperties properties = new LmsMaterialReadProperties();
    private MutableClock clock;
    private LmsTextDiskCache cache;

    @BeforeEach
    void setUp() {
        properties.setCacheDir(dir.resolve("cache").toString());
        clock = new MutableClock(Instant.now());
        cache = new LmsTextDiskCache(properties, new ObjectMapper(), clock);
    }

    private void put(String owner, String contentId, String text) throws IOException {
        Path work = cache.newWorkFile();
        Files.writeString(work, text);
        cache.put(owner, new CachedMaterial(contentId, 1L, "과목", "1주차", "제목", "a.txt", "txt",
                null, List.of(), text.length(), true), work);
    }

    @Test
    void readsCharacterSlicesForTheSameOwnerOnly() throws IOException {
        put("owner-a", "c1", "가나다라마바사");

        assertThat(cache.read("owner-a", "c1", 2, 3)).get()
                .satisfies(page -> assertThat(page.text()).isEqualTo("다라마"));
        assertThat(cache.read("owner-b", "c1", 0, 3)).isEmpty();
        assertThat(LmsTextDiskCache.key("owner-a", "c1")).isNotEqualTo(LmsTextDiskCache.key("owner-b", "c1"));
    }

    @Test
    void entriesExpireAfterTheTtlAndTheSweepDeletesThem() throws IOException {
        put("owner", "c1", "본문");
        Path text = dir.resolve("cache").resolve(LmsTextDiskCache.key("owner", "c1") + ".txt");
        Files.setLastModifiedTime(text, FileTime.from(clock.instant()));

        clock.advance(properties.getCacheTtl().plusSeconds(1));
        cache.sweep();

        assertThat(cache.read("owner", "c1", 0, 10)).isEmpty();
        assertThat(files()).isEmpty();
    }

    @Test
    void leastRecentlyReadEntriesAreEvictedOverTheEntryCap() throws IOException {
        properties.setCacheMaxEntries(2);
        put("owner", "c1", "one");
        put("owner", "c2", "two");
        Path firstMeta = dir.resolve("cache").resolve(LmsTextDiskCache.key("owner", "c1") + ".json");
        Path secondMeta = dir.resolve("cache").resolve(LmsTextDiskCache.key("owner", "c2") + ".json");
        Files.setLastModifiedTime(firstMeta, FileTime.from(Instant.now().minusSeconds(60)));
        Files.setLastModifiedTime(secondMeta, FileTime.from(Instant.now().minusSeconds(30)));

        put("owner", "c3", "three");

        assertThat(cache.read("owner", "c1", 0, 10)).isEmpty();
        assertThat(cache.read("owner", "c2", 0, 10)).isPresent();
        assertThat(cache.read("owner", "c3", 0, 10)).isPresent();
    }

    @Test
    void startupWipesOnlyFilesThisCacheCreates() throws IOException {
        put("owner", "c1", "본문");
        Path foreign = Files.writeString(dir.resolve("cache").resolve("keep-me.json"), "{}");
        Files.writeString(dir.resolve("cache").resolve("work-123.tmp"), "partial");

        new LmsTextDiskCache(properties, new ObjectMapper(), clock);

        assertThat(files()).containsExactly(foreign);
    }

    private List<Path> files() throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve("cache"))) {
            return files.toList();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
