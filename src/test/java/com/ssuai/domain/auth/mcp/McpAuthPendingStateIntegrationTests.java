package com.ssuai.domain.auth.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * A private tool called while a provider is unlinked answers AUTH_REQUIRED with a login link. Calling
 * such a tool again (a client retry, or polling to see whether the user has finished) must hand back
 * the same link rather than cancel the login in progress.
 */
@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpAuthPendingStateIntegrationTests {

    @Autowired private McpAuthService authService;
    @Autowired private McpSessionRepository sessionRepository;
    @Autowired private McpAuthStateRepository stateRepository;

    @BeforeEach
    void clean() {
        stateRepository.deleteAll();
        sessionRepository.deleteAll();
    }

    @Test
    void repeatedAuthRequiredKeepsTheLoginInProgressUsable() {
        McpAuthSession session = authService.createSession();

        McpAuthStateEntry first = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);
        McpAuthStateEntry second = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);

        assertThat(second.state()).isEqualTo(first.state());
        assertThat(second.authRevision()).isEqualTo(first.authRevision());
        assertThat(authService.consumeState(first.state())).isPresent();
    }

    @Test
    void pendingStateIsScopedToItsProvider() {
        McpAuthSession session = authService.createSession();

        McpAuthStateEntry library = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);
        McpAuthStateEntry lms = authService.pendingOrNewState(session.id(), McpProviderType.LMS);

        assertThat(lms.state()).isNotEqualTo(library.state());
        assertThat(authService.peekState(library.state())).isPresent();
    }

    @Test
    void explicitStartAuthStillSupersedesThePendingLogin() {
        McpAuthSession session = authService.createSession();
        McpAuthStateEntry pending = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);

        McpAuthStateEntry restarted = authService.generateState(session.id(), McpProviderType.LIBRARY);

        assertThat(restarted.state()).isNotEqualTo(pending.state());
        assertThat(authService.consumeState(pending.state())).isEmpty();
        assertThat(authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY).state())
                .isEqualTo(restarted.state());
    }

    @Test
    void consumedStateIsNotHandedOutAgain() {
        McpAuthSession session = authService.createSession();
        McpAuthStateEntry first = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);
        authService.consumeState(first.state());

        McpAuthStateEntry next = authService.pendingOrNewState(session.id(), McpProviderType.LIBRARY);

        assertThat(next.state()).isNotEqualTo(first.state());
    }
}
