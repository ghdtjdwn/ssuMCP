package com.ssuai.global.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LogTextTests {

    @Test
    void keepsAParserErrorReadable() {
        assertThat(LogText.oneLine(
                "WebDynpro engine error: Element General Chapel Information has no content: No data provided", 200))
                .isEqualTo("WebDynpro engine error: Element General Chapel Information has no content: No data provided");
    }

    @Test
    void keepsOnlyTheFirstLineAndBoundsLength() {
        assertThat(LogText.oneLine("first line\nsecond line with detail", 200)).isEqualTo("first line");
        assertThat(LogText.oneLine("word ".repeat(100), 200)).hasSize(200);
        assertThat(LogText.oneLine(null, 200)).isEmpty();
    }

    @Test
    void redactsCookiesTokensAndSignedUrls() {
        String line = LogText.oneLine("Request error: error sending request for url "
                + "(https://saint.ssu.ac.kr/irj/portal?sToken=abc123&sIdno=20241234) "
                + "Cookie: MYSAPSSO2=AjExMDAgAA1wb3J0YWw6MjAyNDEyMzSIAAdkZWZhdWx0AQAIMjAyNDEyMzQ "
                + "session_id=s3cr3t", 300);

        assertThat(line)
                .doesNotContain("abc123")
                .doesNotContain("20241234")
                .doesNotContain("AjExMDAg")
                .doesNotContain("s3cr3t")
                .contains("Request error");
    }
}
