package com.ssuai.domain.auth.saint;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.SchoolSignInGate;
import com.ssuai.domain.saint.connector.RusaintAuthenticatedSession;
import com.ssuai.domain.saint.connector.RusaintClient;
import com.ssuai.domain.saint.connector.RusaintClientException;
import com.ssuai.domain.saint.connector.RusaintFailureClassifier;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;

/**
 * Confirms a SSU student's identity through rusaint using the one-shot SmartID
 * token pair received by the callback controller.
 *
 * <p>The old Java implementation consumed {@code sToken} / {@code sIdno} to
 * build a raw portal cookie header and then reimplemented SAP WebDynpro in
 * Java. The rusaint path consumes the same one-shot token once, stores
 * rusaint's serialized session JSON in {@link SaintSessionStore}, and lets
 * rusaint own the SAP protocol details.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>{@code sToken} / {@code sIdno} are method-scoped locals and never logged.
 *   <li>Serialized rusaint session JSON is encrypted in {@link SaintSessionStore}.
 *   <li>Cookie, token, and session JSON values are never echoed into responses or logs.
 * </ul>
 */
@Service
public class SaintSsoService {

    private static final Logger log = LoggerFactory.getLogger(SaintSsoService.class);

    private final SaintSessionStore sessionStore;
    private final RusaintClient rusaintClient;
    private final SchoolSignInGate signInGate;

    public SaintSsoService(SaintSessionStore sessionStore, RusaintClient rusaintClient, SchoolSignInGate signInGate) {
        this.sessionStore = sessionStore;
        this.rusaintClient = rusaintClient;
        this.signInGate = signInGate;
    }

    public UsaintAuthResult authenticate(String sToken, String sIdno) {
        return authenticateForSession(sToken, sIdno, null);
    }

    /**
     * Authenticates once and stores the resulting credential under the exact MCP
     * session namespace. A null namespace retains the web/JWT compatibility key.
     */
    public UsaintAuthResult authenticateForSession(
            String sToken, String sIdno, String ownerSessionKey) {
        if (sToken == null || sToken.isBlank()) {
            throw new SaintAuthFailedException("sToken is required");
        }
        if (sIdno == null || sIdno.isBlank()) {
            throw new SaintAuthFailedException("sIdno is required");
        }

        try {
            RusaintAuthenticatedSession session =
                    signInGate.run(() -> rusaintClient.authenticateWithToken(sIdno.trim(), sToken));
            String credentialKey = ownerSessionKey == null || ownerSessionKey.isBlank()
                    ? session.studentId()
                    : ownerSessionKey;
            sessionStore.putForSession(
                    credentialKey, session.studentId(), new PortalCookies(session.sessionJson()));
            log.info("saint rusaint session stored: studentFp={}",
                    SaintSessionStore.fingerprint(session.studentId()));
            return new UsaintAuthResult(
                    session.studentId(),
                    session.name(),
                    session.major(),
                    session.enrollmentStatus());
        } catch (RusaintClientException exception) {
            if (RusaintFailureClassifier.classify(exception, "sign-in") instanceof ConnectorUnavailableException) {
                throw new SaintPortalUnavailableException("u-SAINT unavailable during sign-in", exception);
            }
            throw new SaintAuthFailedException("rusaint token authentication failed", exception);
        } catch (ConnectorRateLimitedException busy) {
            // Both callbacks answer this with their "try again later" page.
            throw new SaintPortalUnavailableException("too many sign-ins in progress", busy);
        }
    }
}
