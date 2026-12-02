package com.ssuai.global.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.auth.mcp.McpSessionRepository;

class AccessIdentityTests {

    static final String KEY = "test-usage-hmac-key-0123456789abcdef";

    @Test
    void userRefIsSsuAgentsUsageRefByteForByte() {
        // Computed with ssuAgent: USAGE_HMAC_KEY=<KEY> python -c "from ssu_agent import usage;
        // print(usage.display_ref(usage.user_ref('20231234')))"
        AccessIdentity identity = identity(KEY, "");
        assertThat(identity.userRef("20231234")).isEqualTo("u:f8bbb7da574ced40");
        assertThat(identity.userRef("20201111")).isEqualTo("u:da6e40741002a30a");
    }

    @Test
    void withoutTheKeyEveryUserIsAnonAndNoIdLeaks() {
        AccessIdentity identity = identity("", "");
        assertThat(identity.userRef("20231234")).isEqualTo("anon");
        assertThat(identity.mcpStudentId(null, null)).isNull();
        assertThat(identity.sessionRef("web:20231234:2026-12-02")).matches("s:[0-9a-f]{16}");
    }

    @Test
    void keyCanComeFromAFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("key");
        Files.writeString(file, KEY + "\n");
        assertThat(identity("", file.toString()).userRef("20231234")).isEqualTo("u:f8bbb7da574ced40");
    }

    @Test
    void sessionRefsAreStableAndDoNotRevealTheScope() {
        AccessIdentity identity = identity(KEY, "");
        String ref = identity.sessionRef("mcp:abc");
        assertThat(ref).matches("s:[0-9a-f]{16}").isEqualTo(identity.sessionRef("mcp:abc"))
                .isNotEqualTo(identity.sessionRef("mcp:abd"));
        assertThat(identity.sessionRef(null)).isEqualTo("none");
    }

    @Test
    void aSlowLookupNeverHoldsTheCallerAndFillsTheCacheLater() throws Exception {
        McpSessionRepository sessions = mock(McpSessionRepository.class);
        when(sessions.findStudentIdBySessionId(eq("slow"), any())).thenAnswer(invocation -> {
            Thread.sleep(1_000);
            return List.of("20231234");
        });
        AccessIdentity identity = new AccessIdentity(KEY, "", sessions, Clock.systemUTC());

        long start = System.nanoTime();
        assertThat(identity.mcpStudentId("slow", null)).isNull();
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(800);

        Thread.sleep(1_200);
        assertThat(identity.mcpStudentId("slow", null)).isEqualTo("20231234");
    }

    static AccessIdentity identity(String key, String file) {
        return new AccessIdentity(key, file, mock(McpSessionRepository.class), Clock.systemUTC());
    }
}
