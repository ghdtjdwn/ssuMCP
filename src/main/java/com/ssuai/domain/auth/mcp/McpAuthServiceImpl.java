package com.ssuai.domain.auth.mcp;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ssuai.global.access.AccessLog;

@Service
class McpAuthServiceImpl implements McpAuthService {

    // A link with less than this left is not worth handing out again; start a fresh attempt instead.
    private static final Duration MIN_REUSABLE_STATE_LIFETIME = Duration.ofMinutes(2);
    private static final Duration REPEAT_CALLBACK_WAIT = Duration.ofSeconds(3);

    private final McpAuthSessionStore sessionStore;
    private final McpAuthStateStore stateStore;
    private final AccessLog accessLog;

    McpAuthServiceImpl(McpAuthSessionStore sessionStore, McpAuthStateStore stateStore, AccessLog accessLog) {
        this.sessionStore = sessionStore;
        this.stateStore = stateStore;
        this.accessLog = accessLog;
    }

    @Override
    public Optional<McpAuthSession> find(String idValue) {
        return sessionStore.find(idValue);
    }

    @Override
    public McpAuthSession getOrCreate(String idValue) {
        if (idValue != null && !idValue.isBlank()) {
            Optional<McpAuthSession> existing = sessionStore.find(idValue);
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        return created(sessionStore.create());
    }

    @Override
    public McpAuthSession createSession() {
        return created(sessionStore.create());
    }

    private McpAuthSession created(McpAuthSession session) {
        accessLog.session("create", session.id().value());
        return session;
    }

    @Override
    @Transactional
    public McpAuthStateEntry generateState(McpAuthSessionId sessionId, McpProviderType provider) {
        long revision = sessionStore.beginAuthentication(sessionId, provider);
        stateStore.invalidateForProvider(sessionId, provider);
        return stateStore.generate(sessionId, provider, revision);
    }

    @Override
    public McpAuthStateEntry pendingOrNewState(McpAuthSessionId sessionId, McpProviderType provider) {
        return stateStore.findPending(sessionId, provider, MIN_REUSABLE_STATE_LIFETIME)
                .orElseGet(() -> generateState(sessionId, provider));
    }

    @Override
    public Optional<McpAuthStateEntry> peekState(String state) {
        return stateStore.peek(state);
    }

    @Override
    public Optional<McpAuthStateEntry> consumeState(String state) {
        return stateStore.consume(state);
    }

    @Override
    public void finishCallback(String state, boolean linked) {
        stateStore.finishUse(state, linked);
    }

    @Override
    public Optional<McpAuthStateStore.Use> previousCallback(String state) {
        // A duplicate usually arrives within ~100 ms of the first; wait briefly, then show "in progress".
        return stateStore.previousUse(state, REPEAT_CALLBACK_WAIT);
    }

    @Override
    public Optional<McpAuthSession> findByTransportId(String transportId) {
        return sessionStore.findByTransportId(transportId);
    }

    @Override
    public Optional<McpAuthSession> findByOauthSubject(String oauthSubject) {
        return sessionStore.findByOauthSubject(oauthSubject);
    }

    @Override
    public boolean bindTransportId(McpAuthSessionId sessionId, String transportId) {
        return sessionStore.bindTransportId(sessionId, transportId);
    }

    @Override
    public void bindOauthSubject(McpAuthSessionId sessionId, String oauthSubject) {
        sessionStore.bindOauthSubject(sessionId, oauthSubject);
    }

    @Override
    public boolean bindOrVerifyOauthSubject(McpAuthSessionId sessionId, String oauthSubject) {
        return sessionStore.bindOrVerifyOauthSubject(sessionId, oauthSubject);
    }

    @Override
    public boolean verifyOauthSubject(McpAuthSessionId sessionId, String oauthSubject) {
        return sessionStore.verifyOauthSubject(sessionId, oauthSubject);
    }

    @Override
    public void linkProvider(McpAuthSessionId sessionId, McpProviderType provider, String principalKey) {
        sessionStore.linkProvider(sessionId, provider, principalKey);
    }

    @Override
    public boolean linkProviderIfCurrentAttempt(
            McpAuthSessionId sessionId,
            McpProviderType provider,
            String principalKey,
            long expectedRevision) {
        return sessionStore.linkProviderIfCurrentAttempt(
                sessionId, provider, principalKey, expectedRevision);
    }

    @Override
    public boolean ownsProviderCredential(
            String ownerMcpSessionId,
            McpProviderType provider,
            String credentialKey) {
        if (ownerMcpSessionId == null || ownerMcpSessionId.isBlank()
                || provider == null || credentialKey == null || credentialKey.isBlank()) {
            return false;
        }
        return sessionStore.find(ownerMcpSessionId)
                .flatMap(session -> session.provider(provider))
                .map(link -> credentialKey.equals(link.principalKey()))
                .orElse(false);
    }

    @Override
    public <T> T executeWhileProviderCredentialCurrent(
            String ownerMcpSessionId,
            McpProviderType provider,
            String credentialKey,
            Supplier<T> operation) {
        return sessionStore.executeWhileProviderCredentialCurrent(
                ownerMcpSessionId, provider, credentialKey, operation);
    }

    @Override
    public void unlinkProvider(McpAuthSessionId sessionId, McpProviderType provider) {
        sessionStore.unlinkProvider(sessionId, provider);
    }

    @Override
    public Optional<McpProviderLink> unlinkProviderAndGetLink(
            McpAuthSessionId sessionId, McpProviderType provider) {
        return sessionStore.unlinkProviderAndGetLink(sessionId, provider);
    }

    @Override
    public void invalidateSession(McpAuthSessionId sessionId) {
        sessionStore.invalidate(sessionId);
    }
}
