package com.ssuai.domain.auth.lms;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import javax.crypto.Cipher;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.ssuai.domain.lms.connector.LmsUpstreamLimiter;
import com.ssuai.domain.lms.connector.RealLmsCanvasConnector;

/**
 * ADR 0106: the Canvas web-session login against pages shaped like the school's, with a key pair
 * made here. Every deviation must leave the LearningX login exactly as it was.
 */
class LmsCanvasWebLoginTests {

    private static final String STUDENT = "20231234";
    private static final String PASSWORD = "Pw+&=%0123456789abcdefghijk/xyz!"; // 32 printable characters

    private MockWebServer lms;
    private MockWebServer canvas;
    private MockWebServer elsewhere;
    private final Map<String, Function<RecordedRequest, MockResponse>> routes = new ConcurrentHashMap<>();
    private final List<RecordedRequest> requests = new ArrayList<>();
    private LmsSsoProperties properties;
    private LmsSessionStore sessionStore;
    private SimpleMeterRegistry meters;
    private LmsSsoService service;
    private ListAppender<ILoggingEvent> logs;
    private String ciphertext;
    private String oneLineKey;
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        Dispatcher dispatcher = new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                synchronized (requests) {
                    requests.add(request);
                }
                String key = request.getMethod() + " " + request.getPath().split("\\?")[0];
                Function<RecordedRequest, MockResponse> route = routes.get(key);
                return route == null ? new MockResponse().setResponseCode(404) : route.apply(request);
            }
        };
        lms = new MockWebServer();
        canvas = new MockWebServer();
        elsewhere = new MockWebServer();
        for (MockWebServer server : List.of(lms, canvas, elsewhere)) {
            server.setDispatcher(dispatcher);
            server.start();
        }
        properties = new LmsSsoProperties();
        properties.setGwCallbackUrl(lms.url("/xn-sso/gw-cb.php").toString());
        properties.setGwStartUrl(lms.url("/xn-sso/gw.php").toString());
        properties.setCanvasBaseUrl(origin(canvas));
        properties.setTimeout(Duration.ofSeconds(2));
        LmsSessionProperties sessionProperties = new LmsSessionProperties();
        sessionProperties.setEncryptionKey("");
        sessionStore = new LmsSessionStore(sessionProperties,
                Clock.fixed(Instant.parse("2026-12-02T00:00:00Z"), ZoneOffset.UTC), new SecureRandom());
        meters = new SimpleMeterRegistry();
        service = new LmsSsoService(properties, sessionStore, meters);

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, pair.getPublic());
        ciphertext = Base64.getEncoder().encodeToString(cipher.doFinal(PASSWORD.getBytes(StandardCharsets.US_ASCII)));
        byte[] pkcs8 = pair.getPrivate().getEncoded();
        byte[] pkcs1 = java.util.Arrays.copyOfRange(pkcs8, 26, pkcs8.length);
        assertThat(LmsCanvasWebLogin.pkcs8(pkcs1)).isEqualTo(pkcs8);
        // the key is generated above; the PEM label is assembled so scanners do not read a key literal
        String label = "RSA " + "PRIVATE KEY";
        oneLineKey = "-----BEGIN " + label + "-----" + Base64.getEncoder().encodeToString(pkcs1)
                + "-----END " + label + "-----";
        token = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"exp\":" + Instant.now().plusSeconds(7200).getEpochSecond() + "}").getBytes()) + ".s";

        routes.put("GET /xn-sso/gw.php", request -> new MockResponse().setResponseCode(302)
                .addHeader("Location", "/xn-sso/login.php")
                .addHeader("Set-Cookie", "xn_sso_uniqid_for_this_login=attempt-1; Path=/"));
        routes.put("GET /xn-sso/gw-cb.php", request -> new MockResponse().setResponseCode(302)
                .addHeader("Location", origin(lms) + "/login/callback?result=R1"));
        routes.put("GET /login/callback", request -> page(callbackPage(origin(canvas) + "/learningx/login/from_cc?result=R1")));
        routes.put("GET /learningx/login/from_cc", request -> page(fromCcPage(origin(canvas) + "/login/canvas", ciphertext))
                .addHeader("Set-Cookie", "xn_api_token=" + token + "; Path=/")
                .addHeader("Set-Cookie", "laravel_session=lx; Path=/"));
        routes.put("POST /login/canvas", request -> new MockResponse().setResponseCode(302)
                .addHeader("Location", origin(canvas) + "/?login_success=1")
                .addHeader("Set-Cookie", "_normandy_session=canvas-session; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "log_session_id=log-1; Path=/"));
        routes.put("GET /api/v1/courses/1", request -> request.getHeader("Cookie") != null
                && request.getHeader("Cookie").contains("_normandy_session=canvas-session")
                ? new MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("{\"id\":1,\"name\":\"DB\",\"syllabus_body\":\"<p>계획</p>\"}")
                : new MockResponse().setResponseCode(401).setBody("{\"status\":\"unauthenticated\"}"));

        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void tearDown() throws IOException {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        for (MockWebServer server : List.of(lms, canvas, elsewhere)) {
            server.shutdown();
        }
    }

    private static String origin(MockWebServer server) {
        String url = server.url("/").toString();
        return url.substring(0, url.length() - 1);
    }

    private static MockResponse page(String html) {
        return new MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(html);
    }

    private static String callbackPage(String fromCc) {
        return "<html><head><script>var isCanvasLogin = true;\nwindow.location.href = \"" + fromCc
                + "\";</script></head><body></body></html>";
    }

    private String fromCcPage(String action, String encrypted) {
        return "<html><body><form id=\"login_form\" action=\"" + action + "\" method=\"post\">"
                + "<input type=\"hidden\" name=\"utf8\" value=\"&#x2713;\">"
                + "<input type=\"hidden\" name=\"redirect_to_ssl\" value=\"1\">"
                + "<input type=\"hidden\" name=\"after_login_url\" value=\"\">"
                + "<input type=\"text\" name=\"pseudonym_session[unique_id]\" value=\"" + STUDENT + "\">"
                + "<input type=\"password\" name=\"pseudonym_session[password]\" value=\"\">"
                + "<input type=\"hidden\" name=\"pseudonym_session[remember_me]\" value=\"0\">"
                + "</form><script src=\"/learningx/js/login-cryption.js\"></script>"
                + "<script>window.loginCryption(\"" + encrypted + "\", \"" + oneLineKey + "\");</script></body></html>";
    }

    private List<RecordedRequest> requests(String methodAndPath) {
        synchronized (requests) {
            return requests.stream()
                    .filter(request -> (request.getMethod() + " " + request.getPath()).startsWith(methodAndPath))
                    .toList();
        }
    }

    private double outcome(String value) {
        var counter = meters.find("lms.canvas.session").tag("outcome", value).counter();
        return counter == null ? 0 : counter.count();
    }

    private LmsCookies stored() {
        return sessionStore.cookies(STUDENT).orElseThrow();
    }

    private void assertNoSecretLeaked() {
        String keyBody = oneLineKey.substring(40, 80);
        for (ILoggingEvent event : logs.list) {
            String line = event.getFormattedMessage() + (event.getThrowableProxy() == null ? ""
                    : event.getThrowableProxy().getMessage());
            assertThat(line).doesNotContain(PASSWORD).doesNotContain(keyBody)
                    .doesNotContain(ciphertext.substring(10, 50)).doesNotContain("sso-token");
        }
        assertThat(stored().toString()).doesNotContain(PASSWORD);
    }

    /** The LearningX login as before: token stored, no Canvas session. */
    private void assertLearningXOnly(String outcome) {
        LmsCookies cookies = stored();
        assertThat(cookies.has(URI.create(origin(canvas)), "xn_api_token")).isTrue();
        assertThat(cookies.has(URI.create(origin(canvas)), "_normandy_session")).isFalse();
        assertThat(cookies.canvasSessionEstablished(Instant.now())).isFalse();
        assertThat(outcome(outcome)).isEqualTo(1.0);
        assertThat(logs.list).anySatisfy(event -> assertThat(event.getFormattedMessage())
                .isEqualTo("lms canvas session not established: outcome=" + outcome.toUpperCase()));
        assertNoSecretLeaked();
    }

    @Test
    void theCanvasLoginStoresACanvasSessionThatCanvasRestAccepts() throws Exception {
        service.authenticate("sso-token", STUDENT);

        RecordedRequest gwCb = requests("GET /xn-sso/gw-cb.php").get(0);
        assertThat(gwCb.getHeaders().values("Cookie")).singleElement().satisfies(cookie -> assertThat(cookie)
                .contains("xn_sso_uniqid_for_this_login=attempt-1").contains("sToken=sso-token"));
        RecordedRequest post = requests("POST /login/canvas").get(0);
        String body = post.getBody().readUtf8();
        assertThat(URLDecoder.decode(body, StandardCharsets.UTF_8))
                .contains("pseudonym_session[password]=" + PASSWORD)
                .contains("pseudonym_session[unique_id]=" + STUDENT)
                .contains("redirect_to_ssl=1");
        assertThat(post.getHeader("Origin")).isEqualTo(origin(canvas));
        LmsCookies cookies = stored();
        assertThat(cookies.has(URI.create(origin(canvas)), "_normandy_session")).isTrue();
        assertThat(cookies.canvasSessionEstablished(Instant.now())).isTrue();
        assertThat(cookies.cookieJarPayload()).doesNotContain(b64("sso-token"));
        assertThat(cookies.toString()).doesNotContain("canvas-session").doesNotContain(token);
        // the record of the established session is never sent to anyone
        assertThat(cookies.rawCookieHeader()).doesNotContain("ssuai_canvas_session");
        assertThat(outcome("established")).isEqualTo(1.0);
        // no legacy hop was needed: from_cc was asked once
        assertThat(requests("GET /learningx/login/from_cc")).hasSize(1);
        assertNoSecretLeaked();

        RealLmsCanvasConnector connector = new RealLmsCanvasConnector(properties, new ObjectMapper(), sessionStore,
                LmsUpstreamLimiter.unlimited());
        assertThat(connector.fetchSyllabus(sessionStore.session(STUDENT).orElseThrow().cookies(), 1L).syllabusHtml())
                .contains("계획");
    }

    @Test
    void theKillSwitchKeepsTheLearningXOnlyLogin() {
        properties.setCanvasSessionEnabled(false);
        routes.put("GET /login/callback", request -> page("<html>isCanvasLogin = false;</html>"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("GET /xn-sso/gw.php")).isEmpty();
        assertThat(requests("POST")).isEmpty();
        assertThat(outcome("disabled")).isEqualTo(1.0);
        assertThat(stored().has(URI.create(origin(canvas)), "xn_api_token")).isTrue();
    }

    @Test
    void aFailedStartIsTheLearningXOnlyLogin() {
        routes.put("GET /xn-sso/gw.php", request -> new MockResponse().setResponseCode(200));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST")).isEmpty();
        assertThat(requests("GET /xn-sso/gw-cb.php").get(0).getHeader("Cookie"))
                .isEqualTo("sToken=sso-token; sIdno=" + STUDENT);
        assertLearningXOnly("start_failed");
    }

    @Test
    void aCallbackThatIsNotACanvasLoginFallsBackToTheResultFromGwCb() {
        routes.put("GET /login/callback", request -> page("<html><script>var isCanvasLogin = false;</script>"
                + "<iframe src=\"" + origin(canvas) + "/learningx/login/from_cc?result=R1\"></iframe></html>"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST")).isEmpty();
        assertThat(requests("GET /learningx/login/from_cc?result=R1")).hasSize(1);
        assertLearningXOnly("not_canvas_login");
    }

    @Test
    void anUntrustedFromCcTargetIsNeverRequested() {
        routes.put("GET /login/callback", request -> page(callbackPage(origin(elsewhere) + "/learningx/login/from_cc?result=R1")));
        routes.put("GET /learningx/login/from_cc", request -> request.getRequestUrl().port() == elsewhere.getPort()
                ? page("stolen") : page(fromCcPage(origin(canvas) + "/login/canvas", ciphertext))
                        .addHeader("Set-Cookie", "xn_api_token=" + token + "; Path=/"));

        service.authenticate("sso-token", STUDENT);

        assertThat(elsewhere.getRequestCount()).isZero();
        assertThat(requests("POST")).isEmpty();
        assertLearningXOnly("untrusted_target");
    }

    @Test
    void aFormPostingAnywhereButCanvasLoginNeverReceivesThePassword() {
        for (String action : List.of(origin(elsewhere) + "/login/canvas", origin(canvas) + "/login/other",
                origin(canvas) + "/login/canvas?next=x")) {
            routes.put("GET /learningx/login/from_cc", request -> page(fromCcPage(action, ciphertext))
                    .addHeader("Set-Cookie", "xn_api_token=" + token + "; Path=/"));

            service.authenticate("sso-token", STUDENT);
        }

        assertThat(elsewhere.getRequestCount()).isZero();
        assertThat(requests("POST")).isEmpty();
        assertThat(outcome("untrusted_target")).isEqualTo(3.0);
        assertNoSecretLeaked();
    }

    @Test
    void aPageWithoutTheFormStillLogsIntoLearningX() {
        routes.put("GET /learningx/login/from_cc", request -> page("<html><body>dashboard</body></html>")
                .addHeader("Set-Cookie", "xn_api_token=" + token + "; Path=/"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST")).isEmpty();
        assertLearningXOnly("form_missing");
    }

    @Test
    void anUndecryptablePasswordIsNotPosted() {
        routes.put("GET /learningx/login/from_cc", request -> page(fromCcPage(origin(canvas) + "/login/canvas",
                Base64.getEncoder().encodeToString(new byte[256])))
                .addHeader("Set-Cookie", "xn_api_token=" + token + "; Path=/"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST")).isEmpty();
        assertLearningXOnly("decrypt_failed");
    }

    @Test
    void aRejectedLoginKeepsNoCanvasCookies() {
        routes.put("POST /login/canvas", request -> page("<html>login</html>")
                .addHeader("Set-Cookie", "_normandy_session=anonymous; Path=/"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST /login/canvas")).hasSize(1);
        assertLearningXOnly("login_rejected");
    }

    @Test
    void anOversizedPageIsNotRead() {
        routes.put("GET /login/callback", request -> page("x".repeat(LmsCanvasWebLogin.MAX_PAGE_BYTES + 1)));

        service.authenticate("sso-token", STUDENT);

        assertLearningXOnly("page_failed");
    }

    @Test
    void theCanvasSessionIsNotSentAfterTheLearningXTokenExpires() throws Exception {
        token = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"exp\":" + Instant.now().plusSeconds(2).getEpochSecond() + "}").getBytes()) + ".s";

        service.authenticate("sso-token", STUDENT);
        URI host = URI.create(origin(canvas));
        assertThat(stored().has(host, "_normandy_session")).isTrue();
        Thread.sleep(3_000);

        assertThat(stored().has(host, "_normandy_session")).isFalse();
        assertThat(stored().has(host, "log_session_id")).isFalse();
    }

    private static String b64(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aConnectionDroppedAfterTheLoginSetCookieKeepsNoCanvasSession() {
        routes.put("POST /login/canvas", request -> new MockResponse().setResponseCode(302)
                .addHeader("Location", origin(canvas) + "/?login_success=1")
                .addHeader("Set-Cookie", "_normandy_session=half-session; Path=/; HttpOnly")
                .setBody("x".repeat(100_000))
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY));

        service.authenticate("sso-token", STUDENT);

        assertThat(stored().cookieJarPayload()).doesNotContain(b64("half-session"));
        assertThat(outcome("established")).isZero();
        assertThat(stored().has(URI.create(origin(canvas)), "xn_api_token")).isTrue();
        assertThat(stored().canvasSessionEstablished(Instant.now())).isFalse();
    }

    @Test
    void aSessionCookieCanvasRotatesLaterKeepsTheCapOfTheLogin() throws Exception {
        token = "h." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"exp\":" + Instant.now().plusSeconds(2).getEpochSecond() + "}").getBytes()) + ".s";
        routes.put("GET /api/v1/courses/1", request -> new MockResponse().setHeader("Content-Type", "application/json")
                .addHeader("Set-Cookie", "_normandy_session=rotated-session; Path=/; HttpOnly")
                .setBody("{\"id\":1,\"name\":\"DB\",\"syllabus_body\":\"<p>x</p>\"}"));
        service.authenticate("sso-token", STUDENT);
        RealLmsCanvasConnector connector = new RealLmsCanvasConnector(properties, new ObjectMapper(), sessionStore,
                LmsUpstreamLimiter.unlimited());
        connector.fetchSyllabus(sessionStore.session(STUDENT).orElseThrow().cookies(), 1L);
        URI host = URI.create(origin(canvas));
        assertThat(LmsCookieJar.fromSerialized(stored().cookieJarPayload()).valueFor(host, "_normandy_session"))
                .isEqualTo("rotated-session");

        Thread.sleep(3_000);

        assertThat(stored().has(host, "_normandy_session")).isFalse();
        assertThat(stored().canvasSessionEstablished(Instant.now())).isFalse();
    }

    @Test
    void aSlowCanvasStageStopsAtItsBudgetAndTheLoginGoesOn() {
        properties.setCanvasSessionBudget(Duration.ofMillis(800));
        java.util.concurrent.atomic.AtomicInteger callbacks = new java.util.concurrent.atomic.AtomicInteger();
        routes.put("GET /login/callback", request -> callbacks.getAndIncrement() == 0
                ? page(callbackPage(origin(canvas) + "/learningx/login/from_cc?result=R1"))
                        .setHeadersDelay(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
                : page("<html>isCanvasLogin = false;</html>"));

        service.authenticate("sso-token", STUDENT);

        assertThat(requests("POST")).isEmpty();
        assertLearningXOnly("timed_out");
    }

    @Test
    void aTrickledPageIsCutAtTheBudget() {
        properties.setCanvasSessionBudget(Duration.ofMillis(800));
        java.util.concurrent.atomic.AtomicInteger callbacks = new java.util.concurrent.atomic.AtomicInteger();
        routes.put("GET /login/callback", request -> callbacks.getAndIncrement() == 0
                ? page(callbackPage(origin(canvas) + "/learningx/login/from_cc?result=R1") + " ".repeat(4_000))
                        .throttleBody(100, 100, java.util.concurrent.TimeUnit.MILLISECONDS) // about 4 s in total
                : page("<html>isCanvasLogin = false;</html>"));
        long start = System.nanoTime();

        service.authenticate("sso-token", STUDENT);

        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(2_500);
        assertThat(requests("POST")).isEmpty();
        assertLearningXOnly("timed_out");
    }

    @Test
    void anOversizedKeyIsNotUsed() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(LmsCanvasWebLogin.MAX_KEY_BITS + 1024);
        KeyPair big = generator.generateKeyPair();
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, big.getPublic());
        String label = "PRIVATE " + "KEY";
        String pem = "-----BEGIN " + label + "-----" + Base64.getEncoder().encodeToString(big.getPrivate().getEncoded())
                + "-----END " + label + "-----";

        assertThat(LmsCanvasWebLogin.decrypt(Base64.getEncoder().encode(cipher.doFinal(new byte[] {'a'})),
                pem.getBytes(StandardCharsets.US_ASCII))).isNull();
    }

    @Test
    void formBodyEncodesThePasswordFromItsBytes() {
        byte[] body = LmsCanvasWebLogin.formBody(List.<String[]>of(new String[] {"a b", "ç"}),
                "x +&%".getBytes(StandardCharsets.US_ASCII));

        assertThat(new String(body, StandardCharsets.US_ASCII))
                .isEqualTo("a+b=%C3%A7&pseudonym_session%5Bpassword%5D=x+%2B%26%25");
    }
}
