package com.ssuai.global.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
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

        @GetMapping("/probe/number")
        String number(@RequestParam int floor) {
            return "ok";
        }

        @PostMapping(value = "/probe/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        String body(@RequestBody Map<String, String> body) {
            return "ok";
        }

        @GetMapping("/probe/lms-api")
        String lmsApi() {
            throw new LmsApiException("LMS redirect limit exceeded https://lms.example/secret?token=abc", 502);
        }

        @GetMapping("/probe/lms-missing")
        String lmsMissing() {
            throw new LmsApiException("Canvas resource not found", 404);
        }

        @GetMapping("/probe/lms-guard")
        String lmsGuard() {
            throw new LmsApiException("Only Canvas REST read paths are allowed", 400);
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
    void malformedRequestsAreClientErrorsNotInternalErrors() throws Exception {
        mockMvc.perform(get("/probe/number").param("floor", "zz"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value("floor: 값의 형식이 올바르지 않습니다."));
        mockMvc.perform(get("/probe/number").param("floor", ""))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/probe/body").contentType(MediaType.APPLICATION_JSON).content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("요청 본문을 읽을 수 없습니다."));
        mockMvc.perform(post("/probe/body").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/probe/body").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test
    void localPyxisRateLimiterRefusalIs429NotInternalError() throws Exception {
        mockMvc.perform(get("/probe/pyxis-rate-limited"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.error.code").value("UPSTREAM_RATE_LIMITED"));
    }

    @Test
    void lmsApiExceptionIs503WithoutLeakingUpstreamMessage() throws Exception {
        mockMvc.perform(get("/probe/lms-api"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("CONNECTOR_UNAVAILABLE"))
                .andExpect(jsonPath("$.error.message").value(ErrorCode.CONNECTOR_UNAVAILABLE.getDefaultMessage()))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("lms.example"))));
    }

    @Test
    void lmsNotFoundAndOurOwnGuardAreNotReportedAsAnOutage() throws Exception {
        mockMvc.perform(get("/probe/lms-missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mockMvc.perform(get("/probe/lms-guard"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"));
    }
}
