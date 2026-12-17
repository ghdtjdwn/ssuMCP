package com.ssuai.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebLoginStateTests {

    /** base64url SHA-256 of "test-nonce", as the browser computes it. */
    private static final String STATE = "7QTE6epsSc-c6zkJh4fFuYQlJPlrB-9FMFR2oRyuybQ";

    @Test
    void onlyTheNonceBehindTheStateMatches() {
        assertThat(WebLoginState.matches(STATE, "test-nonce")).isTrue();
        assertThat(WebLoginState.matches(STATE, "other-nonce")).isFalse();
        assertThat(WebLoginState.matches(STATE, STATE)).isFalse();
        assertThat(WebLoginState.matches(STATE, null)).isFalse();
        assertThat(WebLoginState.matches(STATE, "")).isFalse();
        assertThat(WebLoginState.matches(null, "test-nonce")).isFalse();
    }

    @Test
    void aStateIsExactlyOneUnpaddedSha256() {
        assertThat(WebLoginState.wellFormed(STATE)).isTrue();
        assertThat(WebLoginState.wellFormed(STATE + "A")).isFalse();
        assertThat(WebLoginState.wellFormed(STATE.substring(1))).isFalse();
        assertThat(WebLoginState.wellFormed(STATE.substring(1) + "?")).isFalse();
        assertThat(WebLoginState.wellFormed(null)).isFalse();
    }

    @Test
    void untangleSeparatesWhatSmartIdAppendedToTheState() {
        assertThat(WebLoginState.untangle(STATE + "?sToken=a+b=", null, "20231234"))
                .isEqualTo(new WebLoginState.Return(STATE, "a+b=", "20231234"));
        assertThat(WebLoginState.untangle(STATE + "?sToken=tok&sIdno=20231234", null, null))
                .isEqualTo(new WebLoginState.Return(STATE, "tok", "20231234"));
        // Already separate parameters are left as they are.
        assertThat(WebLoginState.untangle(STATE, "tok", "20231234"))
                .isEqualTo(new WebLoginState.Return(STATE, "tok", "20231234"));
        assertThat(WebLoginState.untangle(null, "tok", "20231234"))
                .isEqualTo(new WebLoginState.Return(null, "tok", "20231234"));
    }
}
