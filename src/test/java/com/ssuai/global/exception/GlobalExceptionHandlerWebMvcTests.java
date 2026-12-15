package com.ssuai.global.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;

@ActiveProfiles("test")
@WebMvcTest(GlobalExceptionHandlerWebMvcTests.ProbeController.class)
@Import({GlobalExceptionHandler.class, GlobalExceptionHandlerWebMvcTests.ProbeController.class})
class GlobalExceptionHandlerWebMvcTests {

    @RestController
    static class ProbeController {
        @GetMapping("/probe/missing")
        String missing() throws Exception {
            throw new NoResourceFoundException(HttpMethod.GET, "/probe/missing", "/probe/missing");
        }

        @GetMapping(value = "/probe/json", produces = MediaType.APPLICATION_JSON_VALUE)
        String json() {
            return "{}";
        }

        @GetMapping("/probe/disconnected")
        String disconnected() throws Exception {
            throw new AsyncRequestNotUsableException("ServletOutputStream failed to write");
        }

        @GetMapping("/probe/pyxis-rate-limited")
        String pyxisRateLimited() {
            throw RequestNotPermitted.createRequestNotPermitted(RateLimiter.ofDefaults("pyxis-read-rl"));
        }
    }

    private final MockMvc mockMvc;

    @Autowired
    GlobalExceptionHandlerWebMvcTests(MockMvc mockMvc) {
        this.mockMvc = mockMvc;
    }

    @Test
    void notFoundIsJsonEnvelopeEvenWhenClientAcceptsOnlyHtml() throws Exception {
        mockMvc.perform(get("/probe/missing").accept(MediaType.TEXT_HTML))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void jsonEndpointRequestedAsHtmlOnlyAnswers406NotInternalError() throws Exception {
        mockMvc.perform(get("/probe/json").accept(MediaType.TEXT_HTML))
                .andExpect(status().isNotAcceptable())
                .andExpect(content().string(""));
    }

    @Test
    void clientDisconnectOnStreamIsNotWrittenAsJsonBody() throws Exception {
        mockMvc.perform(get("/probe/disconnected").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(""));
    }

    @Test
    void localPyxisRateLimiterRefusalIs429NotInternalError() throws Exception {
        mockMvc.perform(get("/probe/pyxis-rate-limited"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.error.code").value("UPSTREAM_RATE_LIMITED"));
    }
}
