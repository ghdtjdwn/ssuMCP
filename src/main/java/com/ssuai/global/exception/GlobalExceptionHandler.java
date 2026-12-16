package com.ssuai.global.exception;

import java.time.Duration;
import java.util.Optional;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;

import com.ssuai.global.resilience.PyxisResilience;
import com.ssuai.global.response.ApiResponse;
import com.ssuai.global.response.ErrorResponse;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @Lazy
    @Autowired(required = false)
    private PyxisResilience pyxisResilience;

    public GlobalExceptionHandler() {
    }

    /** Package-private setter for unit tests (avoids Spring context requirement). */
    void setPyxisResilience(PyxisResilience pyxisResilience) {
        this.pyxisResilience = pyxisResilience;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleMethodArgumentNotValidException(
            MethodArgumentNotValidException exception
    ) {
        String message = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .findFirst()
                .map(this::formatFieldError)
                .orElse(ErrorCode.VALIDATION_FAILED.getDefaultMessage());

        return validationFailed(message);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleHandlerMethodValidationException(
            HandlerMethodValidationException exception
    ) {
        String message = exception.getParameterValidationResults()
                .stream()
                .flatMap(result -> result.getResolvableErrors()
                        .stream()
                        .map(error -> formatValidationError(result.getMethodParameter().getParameterName(), error)))
                .findFirst()
                .orElse(ErrorCode.VALIDATION_FAILED.getDefaultMessage());

        return validationFailed(message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConstraintViolationException(
            ConstraintViolationException exception
    ) {
        String message = exception.getConstraintViolations()
                .stream()
                .findFirst()
                .map(this::formatConstraintViolation)
                .orElse(ErrorCode.VALIDATION_FAILED.getDefaultMessage());

        return validationFailed(message);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleMissingServletRequestParameterException(
            MissingServletRequestParameterException exception
    ) {
        return validationFailed(exception.getParameterName() + ": required request parameter is missing");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleMethodArgumentTypeMismatchException(
            MethodArgumentTypeMismatchException exception
    ) {
        return validationFailed(exception.getName() + ": 값의 형식이 올바르지 않습니다.");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleHttpMessageNotReadableException() {
        return validationFailed("요청 본문을 읽을 수 없습니다.");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleNoResourceFoundException(
            NoResourceFoundException exception
    ) {
        log.debug("No resource found: resourcePath={}", exception.getResourcePath());

        ErrorCode errorCode = ErrorCode.NOT_FOUND;
        ErrorResponse errorResponse = new ErrorResponse(
                errorCode.name(),
                "No resource for " + exception.getResourcePath()
        );

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleHttpRequestMethodNotSupportedException(
            HttpRequestMethodNotSupportedException exception
    ) {
        ErrorCode errorCode = ErrorCode.METHOD_NOT_ALLOWED;
        ErrorResponse errorResponse = new ErrorResponse(errorCode.name(), exception.getMessage());

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleApiException(ApiException exception) {
        ErrorCode errorCode = exception.getErrorCode();
        ErrorResponse errorResponse = new ErrorResponse(errorCode.name(), exception.getMessage());

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    @ExceptionHandler(ConnectorTimeoutException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorTimeoutException(
            ConnectorTimeoutException exception
    ) {
        log.warn("Connector exception: code={} type={}",
                ErrorCode.CONNECTOR_TIMEOUT.name(), exception.getClass().getSimpleName(), exception);

        return error(ErrorCode.CONNECTOR_TIMEOUT);
    }

    @ExceptionHandler(ConnectorUnavailableException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorUnavailableException(
            ConnectorUnavailableException exception
    ) {
        log.warn("Connector exception: code={} type={}",
                ErrorCode.CONNECTOR_UNAVAILABLE.name(), exception.getClass().getSimpleName(), exception);

        return error(ErrorCode.CONNECTOR_UNAVAILABLE);
    }

    @ExceptionHandler(LmsApiException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleLmsApiException(LmsApiException exception) {
        if (exception.getStatusCode() == 400) {
            // Our own request guard refused the path or origin: a bug, not an LMS outage.
            return handleException(exception);
        }
        if (exception.getStatusCode() == 404) {
            return error(ErrorCode.NOT_FOUND);
        }
        // An ordinary LMS answer (3xx/4xx, redirect limit), so no stack trace; the message can carry an upstream URL.
        log.warn("LMS exception: code={} type={} upstreamStatus={}",
                ErrorCode.CONNECTOR_UNAVAILABLE.name(), exception.getClass().getSimpleName(), exception.getStatusCode());

        return error(ErrorCode.CONNECTOR_UNAVAILABLE);
    }

    @ExceptionHandler(ConnectorAccessBlockedException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorAccessBlockedException(
            ConnectorAccessBlockedException exception
    ) {
        // Expected while the source keeps refusing this server, so no stack trace.
        log.warn("Connector exception: code={} type={}",
                ErrorCode.SOURCE_ACCESS_BLOCKED.name(), exception.getClass().getSimpleName());

        return error(ErrorCode.SOURCE_ACCESS_BLOCKED);
    }

    @ExceptionHandler(ConnectorRateLimitedException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorRateLimitedException(
            ConnectorRateLimitedException exception
    ) {
        // Expected in bursts under load; a stack trace per 429 would flood the synchronous console appender.
        log.warn("Connector exception: code={} type={}",
                ErrorCode.UPSTREAM_RATE_LIMITED.name(), exception.getClass().getSimpleName());

        return rateLimited(exception.getRetryAfter());
    }

    @ExceptionHandler({RequestNotPermitted.class, BulkheadFullException.class})
    public ResponseEntity<ApiResponse<ErrorResponse>> handleLocalPyxisRefusal(RuntimeException exception) {
        log.warn("Connector exception: code={} type={}",
                ErrorCode.UPSTREAM_RATE_LIMITED.name(), exception.getClass().getSimpleName());

        // Our own limiter refreshes every second, so one second is the earliest useful retry.
        return rateLimited(Duration.ofSeconds(1));
    }

    private ResponseEntity<ApiResponse<ErrorResponse>> rateLimited(Duration retryAfter) {
        ErrorResponse errorResponse = new ErrorResponse(
                ErrorCode.UPSTREAM_RATE_LIMITED.name(),
                ErrorCode.UPSTREAM_RATE_LIMITED.getDefaultMessage());
        ResponseEntity.BodyBuilder response = ResponseEntity.status(ErrorCode.UPSTREAM_RATE_LIMITED.getStatus())
                .contentType(MediaType.APPLICATION_JSON);
        if (retryAfter != null) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds(retryAfter)));
        }
        return response.body(ApiResponse.error(errorResponse));
    }

    @ExceptionHandler(CallNotPermittedException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleCallNotPermittedException(
            CallNotPermittedException exception
    ) {
        log.warn("Circuit breaker open: name={}", exception.getCausingCircuitBreakerName());

        CircuitBreaker.State state = (pyxisResilience != null)
                ? pyxisResilience.circuitBreakerState()
                : CircuitBreaker.State.OPEN;

        String message = (state == CircuitBreaker.State.HALF_OPEN)
                ? "도서관 예약 시스템이 복구 중입니다. 잠시 후 다시 시도해 주세요."
                : ErrorCode.CIRCUIT_OPEN.getDefaultMessage();

        ErrorResponse errorResponse = new ErrorResponse(ErrorCode.CIRCUIT_OPEN.name(), message);
        return ResponseEntity
                .status(ErrorCode.CIRCUIT_OPEN.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    @ExceptionHandler(ConnectorParseException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorParseException(
            ConnectorParseException exception
    ) {
        log.warn("Connector exception: code={} type={}",
                ErrorCode.CONNECTOR_PARSE_ERROR.name(), exception.getClass().getSimpleName(), exception);

        return error(ErrorCode.CONNECTOR_PARSE_ERROR);
    }

    @ExceptionHandler(ConnectorException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleConnectorException(ConnectorException exception) {
        log.warn("Connector exception: code={} type={}",
                ErrorCode.CONNECTOR_ERROR.name(), exception.getClass().getSimpleName(), exception);

        return error(ErrorCode.CONNECTOR_ERROR);
    }

    @ExceptionHandler(ChatUnavailableException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleChatUnavailableException(
            ChatUnavailableException exception
    ) {
        log.warn("Chat exception: code={} type={}",
                ErrorCode.CHAT_UNAVAILABLE.name(), exception.getClass().getSimpleName(), exception);

        return error(ErrorCode.CHAT_UNAVAILABLE);
    }

    @ExceptionHandler(LibrarySeatNotAvailableException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleLibrarySeatNotAvailableException(
            LibrarySeatNotAvailableException exception
    ) {
        log.warn("Library seat exception: code={} pyxisCode={}",
                ErrorCode.SEAT_NOT_AVAILABLE.name(), exception.getPyxisCode());

        return error(ErrorCode.SEAT_NOT_AVAILABLE);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleIllegalArgumentException(
            IllegalArgumentException exception
    ) {
        // Only a message our own code wrote goes to the client: one from the JDK or a library can
        // name internal classes, and may be a bug here rather than bad input.
        StackTraceElement[] stack = exception.getStackTrace();
        if (stack.length > 0 && stack[0].getClassName().startsWith("com.ssuai.")) {
            return validationFailed(exception.getMessage());
        }
        log.warn("IllegalArgumentException from outside our code answered as 400: {} at {}",
                exception, stack.length > 0 ? stack[0] : "unknown");
        return validationFailed("요청 값이 올바르지 않습니다.");
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<Void> handleAsyncRequestTimeout() {
        // An idle SSE / long-poll streaming connection (library seat + reservation
        // intent registries) hit its async timeout. This is normal lifecycle, not a
        // fault: the response is already committed, so nothing is written. Log at
        // DEBUG instead of letting the Exception catch-all record it as an ERROR
        // with a full stack trace — otherwise every idle stream close (~15 per burst
        // in prod) pollutes the error dashboard and alerting.
        log.debug("async request timed out (idle streaming connection closed)");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> handleNotAcceptable(HttpMediaTypeNotAcceptableException exception) {
        // The client said it cannot take JSON, so no error envelope is written.
        log.debug("not acceptable: {}", exception.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> handleAsyncRequestNotUsable(AsyncRequestNotUsableException exception) {
        // The client disconnected from a streaming (SSE) response. The response is
        // unusable and its Content-Type is text/event-stream, so writing the JSON error
        // envelope would only fail with HttpMessageNotWritableException.
        log.debug("client disconnected from streaming response: {}", exception.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<ErrorResponse>> handleException(Exception exception) {
        // Spring's own request errors (unsupported media type, missing header or cookie) carry their
        // 4xx status; without this they were answered and counted as server errors.
        if (exception instanceof org.springframework.web.ErrorResponse rejected
                && rejected.getStatusCode().is4xxClientError()) {
            HttpStatus status = HttpStatus.valueOf(rejected.getStatusCode().value());
            String code = status == HttpStatus.BAD_REQUEST ? ErrorCode.VALIDATION_FAILED.name() : status.name();
            return ResponseEntity
                    .status(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error(new ErrorResponse(code, rejected.getBody().getDetail())));
        }
        log.error("Unhandled exception occurred: exceptionType={}", exception.getClass().getName(), exception);

        ErrorCode errorCode = ErrorCode.INTERNAL_ERROR;
        ErrorResponse errorResponse = new ErrorResponse(errorCode.name(), "Internal server error");

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    private ResponseEntity<ApiResponse<ErrorResponse>> error(ErrorCode errorCode) {
        ErrorResponse errorResponse = new ErrorResponse(errorCode.name(), errorCode.getDefaultMessage());

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    private ResponseEntity<ApiResponse<ErrorResponse>> validationFailed(String message) {
        ErrorCode errorCode = ErrorCode.VALIDATION_FAILED;
        ErrorResponse errorResponse = new ErrorResponse(errorCode.name(), message);

        return ResponseEntity
                .status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorResponse));
    }

    private static long retryAfterSeconds(java.time.Duration retryAfter) {
        long millis = Math.max(0L, retryAfter.toMillis());
        return (millis + 999) / 1000;
    }

    private String formatFieldError(FieldError fieldError) {
        return fieldError.getField() + ": " + fieldError.getDefaultMessage();
    }

    private String formatValidationError(String parameterName, MessageSourceResolvable error) {
        return safeName(parameterName) + ": " + error.getDefaultMessage();
    }

    private String formatConstraintViolation(ConstraintViolation<?> violation) {
        return Optional.ofNullable(violation.getPropertyPath())
                .map(Object::toString)
                .map(path -> path.substring(path.lastIndexOf('.') + 1))
                .map(this::safeName)
                .map(name -> name + ": " + violation.getMessage())
                .orElse(violation.getMessage());
    }

    private String safeName(String name) {
        if (name == null || name.isBlank()) {
            return "request";
        }
        return name;
    }
}
