package com.ssuai.domain.auth.lms;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * The Canvas part of the LMS login (ADR 0106): with the SmartID result of a login that was started
 * as a Canvas login, the LearningX {@code from_cc} page returns Canvas' own login form whose
 * password the page decrypts in the browser (RSA PKCS#1 v1.5, key and ciphertext inline). Doing
 * the same once here yields a Canvas web session, which is the only credential the school offers
 * for the student's assignments, announcements and syllabus over Canvas REST.
 *
 * <p>Every step either matches the measured page shape exactly or stops with an {@link Outcome};
 * the caller then completes the LearningX login as before. Targets taken from the pages are checked
 * against the configured Canvas origin and exact paths before anything is requested, and the
 * password is only ever sent to {@code <canvas>/login/canvas}. The decrypted password, the key and
 * the ciphertext stay in byte arrays that are cleared after use; they are never logged, stored,
 * placed in an exception or turned into a {@code String}.
 */
final class LmsCanvasWebLogin {

    /** Closed set; also the {@code outcome} tag of {@code lms.canvas.session}. */
    enum Outcome {
        ESTABLISHED, DISABLED, START_FAILED, NOT_CANVAS_LOGIN, PAGE_FAILED, UNTRUSTED_TARGET,
        FORM_MISSING, DECRYPT_FAILED, LOGIN_REJECTED, TIMED_OUT, UNEXPECTED
    }

    /** Canvas' session cookies: kept only when the login is established. */
    static final Set<String> SESSION_COOKIES = LmsCookieJar.CANVAS_SESSION_COOKIES;
    static final String SESSION_MARKER = "_normandy_session";
    /** Largest RSA key the page may make us use (the measured key is far smaller). */
    static final int MAX_KEY_BITS = 4096;
    static final String START_COOKIE = "xn_sso_uniqid_for_this_login";
    static final int MAX_PAGE_BYTES = 512 * 1024;
    static final String FROM_CC_PATH = "/learningx/login/from_cc";
    static final String LOGIN_PATH = "/login/canvas";
    static final String PASSWORD_FIELD = "pseudonym_session[password]";
    static final String LOGIN_ID_FIELD = "pseudonym_session[unique_id]";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final Pattern CANVAS_LOGIN = Pattern.compile("isCanvasLogin\\s*=\\s*true\\s*;");
    private static final Pattern LOCATION = Pattern.compile(
            "window\\.location\\.href\\s*=\\s*\"([^\"\\\\\\s]{1,4096})\"");
    private static final byte[] CRYPTION_CALL = "loginCryption(".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_ARGUMENT_BYTES = 16 * 1024;
    /** Without a readable token expiry, the stored Canvas session is not sent after this long. */
    private static final Duration DEFAULT_SESSION_LIFETIME = Duration.ofHours(2);

    private final LmsSsoProperties properties;
    private final URI lmsOrigin;
    private final URI canvasOrigin;

    LmsCanvasWebLogin(LmsSsoProperties properties) {
        this.properties = properties;
        this.lmsOrigin = origin(URI.create(properties.getGwCallbackUrl()));
        this.canvasOrigin = origin(URI.create(properties.getCanvasBaseUrl()));
    }

    /**
     * Step 1: marks this login attempt as a Canvas login. False leaves the attempt as before.
     * {@code deadline} ({@link System#nanoTime()}) bounds the whole Canvas part of one login.
     */
    boolean start(HttpClient client, LmsCookieJar jar, long deadline) {
        try {
            URI uri = URI.create(properties.getGwStartUrl() + "?from=web_redirect&cvs_lgn=true");
            if (!sameOrigin(uri, lmsOrigin) || !jar.permits(uri)) {
                return false;
            }
            HttpResponse<Void> response = client.send(get(uri, lmsOrigin, deadline),
                    HttpResponse.BodyHandlers.discarding());
            return response.statusCode() / 100 == 3 && jar.valueFor(uri, START_COOKIE) != null;
        } catch (IOException | RuntimeException exception) {
            return false; // includes a spent budget and configuration errors: the login goes on as before
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Steps 3–5 after gw-cb answered with {@code callbackLocation}. The jar keeps Canvas session
     * cookies only on {@link Outcome#ESTABLISHED}, and then no longer than the LearningX token.
     */
    Outcome finish(HttpClient client, LmsCookieJar jar, String callbackLocation, long deadline) {
        Outcome outcome = Outcome.UNEXPECTED;
        try {
            outcome = establish(client, jar, callbackLocation, deadline);
        } catch (HttpTimeoutException | TimedOut exception) {
            outcome = Outcome.TIMED_OUT;
        } catch (IOException exception) {
            outcome = Outcome.PAGE_FAILED;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            outcome = Outcome.PAGE_FAILED;
        } catch (RuntimeException unexpected) {
            outcome = Outcome.UNEXPECTED;
        } finally {
            if (outcome == Outcome.ESTABLISHED) {
                jar.recordCanvasSession(bearerExpiry(jar).orElse(Instant.now().plus(DEFAULT_SESSION_LIFETIME)));
            } else {
                // whatever Canvas set during a login that did not complete (even a dropped
                // connection after its Set-Cookie) is not a session and is never kept
                jar.removeNamed(SESSION_COOKIES);
            }
        }
        return outcome;
    }

    /** The Canvas part ran out of its time budget. */
    private static final class TimedOut extends RuntimeException {
        TimedOut() {
            super("canvas login budget spent", null, false, false);
        }
    }

    private Outcome establish(HttpClient client, LmsCookieJar jar, String callbackLocation, long deadline)
            throws IOException, InterruptedException {
        // Step 3: the SmartID callback page names the from_cc page in a script.
        URI callback = parse(callbackLocation);
        if (callback == null || !sameOrigin(callback, lmsOrigin) || !jar.permits(callback)) {
            return Outcome.UNTRUSTED_TARGET;
        }
        byte[] callbackPage = page(client, get(callback, lmsOrigin, deadline), deadline);
        if (callbackPage == null) {
            return Outcome.PAGE_FAILED;
        }
        String callbackHtml = new String(callbackPage, StandardCharsets.UTF_8);
        Matcher location = LOCATION.matcher(callbackHtml);
        if (!CANVAS_LOGIN.matcher(callbackHtml).find() || !location.find()) {
            return Outcome.NOT_CANVAS_LOGIN;
        }
        URI fromCc = parse(location.group(1));
        if (fromCc == null || !sameOrigin(fromCc, canvasOrigin) || !FROM_CC_PATH.equals(fromCc.getPath())
                || fromCc.getRawQuery() == null || !fromCc.getRawQuery().startsWith("result=")
                || fromCc.getRawUserInfo() != null || fromCc.getRawFragment() != null || !jar.permits(fromCc)) {
            return Outcome.UNTRUSTED_TARGET;
        }

        // Step 4: from_cc issues the LearningX token and returns Canvas' login form.
        byte[] formPage = page(client, get(fromCc, lmsOrigin, deadline), deadline);
        if (formPage == null) {
            return Outcome.PAGE_FAILED;
        }
        byte[] ciphertext = null;
        byte[] keyText = null;
        byte[] password = null;
        try {
            int call = indexOf(formPage, CRYPTION_CALL, 0);
            if (call < 0) {
                return Outcome.FORM_MISSING;
            }
            int[] first = quoted(formPage, call + CRYPTION_CALL.length);
            int[] second = first == null ? null : quoted(formPage, skipComma(formPage, first[1] + 1));
            if (second == null) {
                return Outcome.FORM_MISSING;
            }
            ciphertext = Arrays.copyOfRange(formPage, first[0], first[1]);
            keyText = Arrays.copyOfRange(formPage, second[0], second[1]);
            Arrays.fill(formPage, call, second[1] + 1, (byte) ' '); // the rest of the page may become a String
            Form form = form(new String(formPage, StandardCharsets.UTF_8), fromCc);
            if (form == null) {
                return Outcome.FORM_MISSING;
            }
            if (form.action() == null) {
                return Outcome.UNTRUSTED_TARGET;
            }

            // Step 5: the page's own decryption, then the form post, to Canvas only.
            password = decrypt(ciphertext, keyText);
            if (password == null) {
                return Outcome.DECRYPT_FAILED;
            }
            return post(client, jar, form, password, deadline);
        } finally {
            clear(ciphertext);
            clear(keyText);
            clear(password);
            clear(formPage);
        }
    }

    private record Form(URI action, List<String[]> fields) {}

    /** The login form, or null without one; a form whose target is not exactly Canvas' login has a null action. */
    private Form form(String html, URI fromCc) {
        Document document = Jsoup.parse(html, fromCc.toString());
        Element form = document.selectFirst("form#login_form");
        if (form == null) {
            return null;
        }
        List<String[]> fields = new ArrayList<>();
        boolean hasPassword = false;
        boolean hasLoginId = false;
        for (Element input : form.select("input[name]")) {
            String type = input.attr("type").toLowerCase(Locale.ROOT);
            if (type.equals("submit") || type.equals("button") || type.equals("image")
                    || ((type.equals("checkbox") || type.equals("radio")) && !input.hasAttr("checked"))) {
                continue;
            }
            String name = input.attr("name");
            if (PASSWORD_FIELD.equals(name)) {
                hasPassword = true;
                continue; // filled with the decrypted value only while posting
            }
            hasLoginId |= LOGIN_ID_FIELD.equals(name) && !input.attr("value").isBlank();
            fields.add(new String[] {name, input.attr("value")});
        }
        if (!hasPassword || !hasLoginId) {
            return null;
        }
        URI action = parse(form.absUrl("action"));
        boolean exact = action != null && sameOrigin(action, canvasOrigin) && LOGIN_PATH.equals(action.getPath())
                && action.getRawQuery() == null && action.getRawFragment() == null && action.getRawUserInfo() == null
                && "post".equalsIgnoreCase(form.attr("method"));
        return new Form(exact ? action : null, fields);
    }

    private Outcome post(HttpClient client, LmsCookieJar jar, Form form, byte[] password, long deadline)
            throws IOException, InterruptedException {
        byte[] body = formBody(form.fields(), password);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(form.action())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Origin", canvasOrigin.toString())
                    .header("Referer", canvasOrigin + FROM_CC_PATH)
                    .header("User-Agent", USER_AGENT)
                    .timeout(remaining(deadline))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            URI next = response.headers().firstValue("location").map(value -> parse(form.action(), value))
                    .orElse(null);
            boolean success = response.statusCode() / 100 == 3 && next != null && sameOrigin(next, canvasOrigin)
                    && next.getRawQuery() != null && next.getRawQuery().contains("login_success=1")
                    && jar.valueFor(canvasOrigin.resolve("/"), SESSION_MARKER) != null;
            return success ? Outcome.ESTABLISHED : Outcome.LOGIN_REJECTED;
        } finally {
            clear(body);
        }
    }

    /** RSA PKCS#1 v1.5 decryption as the page's JSEncrypt does; null unless it yields a printable password. */
    static byte[] decrypt(byte[] base64Ciphertext, byte[] pemKey) {
        byte[] ciphertext = null;
        byte[] der = null;
        byte[] plain = null;
        try {
            ciphertext = base64(base64Ciphertext, 0, base64Ciphertext.length);
            der = privateKeyDer(pemKey);
            if (ciphertext == null || der == null) {
                return null;
            }
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (!(key instanceof RSAKey rsa) || rsa.getModulus().bitLength() > MAX_KEY_BITS) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, key);
            plain = cipher.doFinal(ciphertext);
            if (plain.length == 0 || plain.length > 256) {
                return null;
            }
            for (byte value : plain) {
                if (value < 0x20 || value > 0x7e) {
                    return null;
                }
            }
            byte[] result = plain;
            plain = null;
            return result;
        } catch (GeneralSecurityException | IllegalArgumentException failed) {
            return null;
        } finally {
            clear(ciphertext);
            clear(der);
            clear(plain);
        }
    }

    /** DER PKCS#8 of a one-line PEM key ({@code RSA PRIVATE KEY} is PKCS#1 and gets wrapped). */
    static byte[] privateKeyDer(byte[] pem) {
        byte[] begin = "-----BEGIN ".getBytes(StandardCharsets.US_ASCII);
        byte[] dashes = "-----".getBytes(StandardCharsets.US_ASCII);
        int start = indexOf(pem, begin, 0);
        int labelEnd = start < 0 ? -1 : indexOf(pem, dashes, start + begin.length);
        if (labelEnd < 0) {
            return null;
        }
        String label = new String(pem, start + begin.length, labelEnd - start - begin.length, StandardCharsets.US_ASCII);
        int end = indexOf(pem, "-----END ".getBytes(StandardCharsets.US_ASCII), labelEnd + dashes.length);
        if (end < 0 || !(label.equals("RSA PRIVATE KEY") || label.equals("PRIVATE KEY"))) {
            return null;
        }
        byte[] der = base64(pem, labelEnd + dashes.length, end);
        if (der == null || label.equals("PRIVATE KEY")) {
            return der;
        }
        try {
            return pkcs8(der);
        } finally {
            clear(der);
        }
    }

    /** PrivateKeyInfo { version 0, rsaEncryption, OCTET STRING pkcs1 }. */
    static byte[] pkcs8(byte[] pkcs1) {
        byte[] version = {0x02, 0x01, 0x00};
        byte[] algorithm = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01,
            0x01, 0x01, 0x05, 0x00};
        byte[] octetLength = derLength(pkcs1.length);
        int innerLength = version.length + algorithm.length + 1 + octetLength.length + pkcs1.length;
        byte[] outerLength = derLength(innerLength);
        byte[] out = new byte[1 + outerLength.length + innerLength];
        int at = 0;
        out[at++] = 0x30;
        at = put(out, at, outerLength);
        at = put(out, at, version);
        at = put(out, at, algorithm);
        out[at++] = 0x04;
        at = put(out, at, octetLength);
        put(out, at, pkcs1);
        return out;
    }

    private static byte[] derLength(int length) {
        if (length < 0x80) {
            return new byte[] {(byte) length};
        }
        int bytes = length > 0xffff ? 3 : length > 0xff ? 2 : 1;
        byte[] out = new byte[bytes + 1];
        out[0] = (byte) (0x80 | bytes);
        for (int i = bytes; i > 0; i--) {
            out[i] = (byte) length;
            length >>>= 8;
        }
        return out;
    }

    private static int put(byte[] out, int at, byte[] value) {
        System.arraycopy(value, 0, out, at, value.length);
        return at + value.length;
    }

    /** Base64 of {@code from..to}, ignoring whitespace and JavaScript escapes such as {@code \n}. */
    private static byte[] base64(byte[] text, int from, int to) {
        byte[] compact = new byte[Math.max(0, to - from)];
        int length = 0;
        try {
            for (int i = from; i < to; i++) {
                byte value = text[i];
                if (value == '\\') {
                    i++;
                } else if (value != ' ' && value != '\n' && value != '\r' && value != '\t') {
                    compact[length++] = value;
                }
            }
            return Base64.getDecoder().decode(Arrays.copyOf(compact, length));
        } catch (IllegalArgumentException malformed) {
            return null;
        } finally {
            clear(compact);
        }
    }

    /** {@code name=value&...} with the password percent-encoded straight from its bytes. */
    static byte[] formBody(List<String[]> fields, byte[] password) {
        StringBuilder head = new StringBuilder();
        for (String[] field : fields) {
            head.append(URLEncoder.encode(field[0], StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(field[1], StandardCharsets.UTF_8)).append('&');
        }
        head.append(URLEncoder.encode(PASSWORD_FIELD, StandardCharsets.UTF_8)).append('=');
        byte[] prefix = head.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] body = new byte[prefix.length + 3 * password.length];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        int at = prefix.length;
        for (byte value : password) {
            if ((value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z') || (value >= '0' && value <= '9')
                    || value == '-' || value == '_' || value == '.' || value == '*') {
                body[at++] = value;
            } else if (value == ' ') {
                body[at++] = '+';
            } else {
                body[at++] = '%';
                body[at++] = (byte) Character.toUpperCase(Character.forDigit((value >> 4) & 0xf, 16));
                body[at++] = (byte) Character.toUpperCase(Character.forDigit(value & 0xf, 16));
            }
        }
        byte[] exact = Arrays.copyOf(body, at);
        clear(body);
        return exact;
    }

    /** {@code [start, end)} of the quoted argument at {@code from} (after spaces), or null. */
    private static int[] quoted(byte[] text, int from) {
        int at = from;
        while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\r' || text[at] == '\t')) {
            at++;
        }
        if (at >= text.length || (text[at] != '"' && text[at] != '\'')) {
            return null;
        }
        byte quote = text[at];
        int start = at + 1;
        for (int i = start; i < text.length && i - start <= MAX_ARGUMENT_BYTES; i++) {
            if (text[i] == '\\') {
                i++;
            } else if (text[i] == quote) {
                return new int[] {start, i};
            }
        }
        return null;
    }

    private static int skipComma(byte[] text, int from) {
        int at = from;
        while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\r' || text[at] == '\t')) {
            at++;
        }
        return at < text.length && text[at] == ',' ? at + 1 : text.length;
    }

    private static int indexOf(byte[] text, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= text.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (text[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * A 200 page of at most {@link #MAX_PAGE_BYTES}, or null. Read into one buffer of ours (no
     * intermediate copies), which the caller clears.
     */
    private byte[] page(HttpClient client, HttpRequest request, long deadline)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                return null;
            }
            byte[] buffer = new byte[MAX_PAGE_BYTES + 1];
            int length = 0;
            int read;
            while (length < buffer.length && (read = body.read(buffer, length, buffer.length - length)) > 0) {
                length += read;
                if (deadline - System.nanoTime() <= 0) {
                    // the request timeout covers only the headers; a trickled body ends here
                    clear(buffer);
                    throw new TimedOut();
                }
            }
            if (length > MAX_PAGE_BYTES) {
                clear(buffer);
                return null;
            }
            byte[] page = Arrays.copyOf(buffer, length);
            clear(buffer);
            return page;
        }
    }

    private HttpRequest get(URI uri, URI referer, long deadline) {
        return HttpRequest.newBuilder()
                .uri(uri)
                .header("Referer", referer + "/")
                .header("User-Agent", USER_AGENT)
                .timeout(remaining(deadline))
                .GET()
                .build();
    }

    /** What is left of the Canvas part's budget, capped by the per-request timeout. */
    private Duration remaining(long deadline) {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new TimedOut();
        }
        Duration remaining = Duration.ofNanos(left);
        return remaining.compareTo(properties.getTimeout()) < 0 ? remaining : properties.getTimeout();
    }

    private java.util.Optional<Instant> bearerExpiry(LmsCookieJar jar) {
        String token = jar.valueFor(canvasOrigin.resolve("/"), "xn_api_token");
        return token == null ? java.util.Optional.empty() : LmsCookies.jwtExpiry(token);
    }

    private static URI parse(String value) {
        try {
            return value == null || value.isBlank() ? null : URI.create(value.strip());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static URI parse(URI base, String value) {
        URI relative = parse(value);
        try {
            return relative == null ? null : base.resolve(relative);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static boolean sameOrigin(URI uri, URI origin) {
        return uri.getScheme() != null && uri.getHost() != null
                && uri.getScheme().equalsIgnoreCase(origin.getScheme())
                && uri.getHost().equalsIgnoreCase(origin.getHost())
                && port(uri) == port(origin);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static URI origin(URI uri) {
        return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority());
    }

    private static void clear(byte[] value) {
        if (value != null) {
            Arrays.fill(value, (byte) 0);
        }
    }
}
