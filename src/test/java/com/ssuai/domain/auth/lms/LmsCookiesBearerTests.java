package com.ssuai.domain.auth.lms;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

class LmsCookiesBearerTests {

    private static final Instant NOW = Instant.parse("2026-12-02T12:00:00Z");
    private static final URI CANVAS = URI.create("https://canvas.ssu.ac.kr");
    private static final URI COMMONS = URI.create("https://commons.ssu.ac.kr");

    private static String jwt(String payload) {
        return "h." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".s";
    }

    @Test
    void aJwtPastItsExpIsExpired() {
        assertThat(new LmsCookies("a=1; xn_api_token=" + jwt("{\"exp\":" + NOW.minusSeconds(1).getEpochSecond() + "}"))
                .bearerExpired(CANVAS, NOW)).isTrue();
        assertThat(new LmsCookies("xn_api_token=" + jwt("{\"exp\":" + NOW.plusSeconds(60).getEpochSecond() + "}"))
                .bearerExpired(CANVAS, NOW)).isFalse();
    }

    @Test
    void unreadableTokensAndPlainHeadersAreLeftToTheUpstream() {
        assertThat(new LmsCookies("xn_api_token=opaque").bearerExpired(CANVAS, NOW)).isFalse();
        assertThat(new LmsCookies("xn_api_token=" + jwt("not json")).bearerExpired(CANVAS, NOW)).isFalse();
        assertThat(new LmsCookies("_normandy_session=abc").bearerExpired(CANVAS, NOW)).isFalse();
    }

    @Test
    void aStoredSessionWithoutTheBearerIsExpired() {
        LmsCookieJar jar = LmsCookieJar.empty(List.of("https://canvas.ssu.ac.kr"));

        assertThat(new LmsCookies(null, "key", 1L, jar.serialize()).bearerExpired(CANVAS, NOW)).isTrue();
    }

    @Test
    void withTwoBearerCookiesTheOneForTheApiHostDecides() {
        LmsCookieJar jar = LmsCookieJar.empty(List.of(CANVAS.toString(), COMMONS.toString()));
        jar.applySetCookie(URI.create("https://canvas.ssu.ac.kr/"),
                "xn_api_token=" + jwt("{\"exp\":" + NOW.minusSeconds(1).getEpochSecond() + "}") + "; Path=/");
        jar.applySetCookie(URI.create("https://commons.ssu.ac.kr/"),
                "xn_api_token=" + jwt("{\"exp\":" + NOW.plusSeconds(600).getEpochSecond() + "}") + "; Path=/");
        LmsCookies cookies = new LmsCookies(null, "key", 1L, jar.serialize());

        assertThat(cookies.bearerExpired(CANVAS, NOW)).isTrue();
        assertThat(cookies.bearerExpired(COMMONS, NOW)).isFalse();
    }
}
