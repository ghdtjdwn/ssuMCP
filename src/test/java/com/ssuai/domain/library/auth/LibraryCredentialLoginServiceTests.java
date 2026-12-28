package com.ssuai.domain.library.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibraryAuthRequiredException;

/** Only a real rejection may be reported as a wrong student id or password. */
class LibraryCredentialLoginServiceTests {

    private HttpServer server;
    private LibraryCredentialLoginService service;
    private int status = 200;
    private String body = "";

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/pyxis-api/api/login", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        service = new LibraryCredentialLoginService(
                mock(LibrarySessionStore.class), "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void returnsTheAccessToken() {
        body = "{\"success\":true,\"data\":{\"accessToken\":\"token\"}}";

        assertThat(service.authenticate("20231234", "encrypted")).isEqualTo("token");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "200 | {\"success\":false,\"code\":\"error.login\"}",
            "401 | {}",
            "400 | {}"})
    void rejectedCredentialsAreAnAuthFailure(int upstreamStatus, String upstreamBody) {
        status = upstreamStatus;
        body = upstreamBody;

        assertThatThrownBy(() -> service.authenticate("20231234", "wrong"))
                .isInstanceOf(LibraryAuthRequiredException.class);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "503 | down",
            "200 | <html>maintenance</html>",
            "200 | ''",
            "200 | {\"success\":true}"})
    void outageOrUnreadableAnswerIsNotAnAuthFailure(int upstreamStatus, String upstreamBody) {
        status = upstreamStatus;
        body = upstreamBody;

        assertThatThrownBy(() -> service.authenticate("20231234", "encrypted"))
                .isInstanceOf(ConnectorUnavailableException.class);
    }

    @Test
    void rateLimitIsNotAnAuthFailure() {
        status = 429;

        assertThatThrownBy(() -> service.authenticate("20231234", "encrypted"))
                .isInstanceOf(ConnectorRateLimitedException.class);
    }

    @Test
    void unreachableServerIsNotAnAuthFailure() {
        server.stop(0);

        assertThatThrownBy(() -> service.authenticate("20231234", "encrypted"))
                .isInstanceOf(ConnectorTimeoutException.class);
    }
}
