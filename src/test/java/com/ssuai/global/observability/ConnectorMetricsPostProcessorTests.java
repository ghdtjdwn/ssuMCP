package com.ssuai.global.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.SocketTimeoutException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.ssuai.domain.academic.connector.AcademicPolicyConnector;
import com.ssuai.domain.campus.connector.AcademicCalendarConnector;
import com.ssuai.domain.dorm.connector.DormMealConnector;
import com.ssuai.domain.library.connector.LibraryBookConnector;
import com.ssuai.domain.library.connector.LibraryLoansConnector;
import com.ssuai.domain.library.connector.LibrarySeatConnector;
import com.ssuai.domain.library.reservation.LibraryReservationConnector;
import com.ssuai.domain.lms.connector.LmsAssignmentsConnector;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.meal.connector.MealConnector;
import com.ssuai.domain.meal.dto.MealResponse;
import com.ssuai.domain.notice.connector.DepartmentNoticeConnector;
import com.ssuai.domain.notice.connector.NoticeConnector;
import com.ssuai.domain.saint.connector.SaintChapelConnector;
import com.ssuai.domain.saint.connector.SaintGradesConnector;
import com.ssuai.domain.saint.connector.SaintGraduationConnector;
import com.ssuai.domain.saint.connector.SaintScheduleConnector;
import com.ssuai.domain.saint.connector.SaintScholarshipConnector;
import com.ssuai.global.exception.ConnectorAccessBlockedException;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibraryAuthRequiredException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.exception.SaintSessionExpiredException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ConnectorMetricsPostProcessorTests {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ConnectorMetricsPostProcessor postProcessor = postProcessor(registry);

    @Test
    void mapsEachFailureClassToOneOutcome() {
        Map<Throwable, String> expected = Map.ofEntries(
                Map.entry(new ConnectorTimeoutException(), "timeout"),
                Map.entry(new ConnectorUnavailableException(), "unavailable"),
                Map.entry(new ConnectorAccessBlockedException(), "blocked"),
                Map.entry(new ConnectorRateLimitedException(null, null), "rate_limited"),
                Map.entry(new ConnectorParseException(), "parse"),
                Map.entry(new ConnectorException(), "other"),
                Map.entry(new LmsApiException("x", 429), "rate_limited"),
                Map.entry(new LmsApiException("x", 504), "timeout"),
                Map.entry(new LmsApiException("x", 503), "unavailable"),
                Map.entry(new LmsApiException("x", 404), "other"),
                Map.entry(new LmsSessionExpiredException(), "auth_expired"),
                Map.entry(new SaintSessionExpiredException(), "auth_expired"),
                Map.entry(new LibraryAuthRequiredException(), "auth_expired"),
                Map.entry(new SaintPortalUnavailableException("down"), "unavailable"),
                Map.entry(new SocketTimeoutException(), "timeout"),
                Map.entry(CallNotPermittedException.createCallNotPermittedException(
                        CircuitBreaker.ofDefaults("t")), "local_reject"),
                Map.entry(RequestNotPermitted.createRequestNotPermitted(RateLimiter.ofDefaults("t")), "local_reject"),
                Map.entry(new LibrarySeatNotAvailableException("SEAT_TAKEN"), "ok"),
                Map.entry(new IllegalStateException(), "other"));

        expected.forEach((failure, outcome) -> {
            assertThat(ConnectorMetricsPostProcessor.outcome(failure)).as(failure.getClass().getSimpleName())
                    .isEqualTo(outcome);
            assertThat(ConnectorMetricsPostProcessor.OUTCOMES).contains(outcome);
        });
    }

    @Test
    void theLmsRequestLimiterIsALocalRejectionNotTheSchoolsRateLimit() {
        com.ssuai.domain.lms.connector.LmsUpstreamLimiter limiter = new com.ssuai.domain.lms.connector.LmsUpstreamLimiter();
        limiter.setPerUserBurst(1);
        limiter.setPerUserPerSecond(0.01);
        limiter.setMaxWait(java.time.Duration.ZERO);
        limiter.acquire("owner");

        Throwable throttled = org.assertj.core.api.Assertions.catchThrowable(() -> limiter.acquire("owner"));

        assertThat(ConnectorMetricsPostProcessor.outcome(throttled)).isEqualTo("local_reject");
    }

    @Test
    void everyConnectorInterfaceHasAKnownSystem() {
        Map<Class<?>, String> expected = Map.ofEntries(
                Map.entry(SaintScheduleConnector.class, "saint"),
                Map.entry(SaintGradesConnector.class, "saint"),
                Map.entry(SaintChapelConnector.class, "saint"),
                Map.entry(SaintGraduationConnector.class, "saint"),
                Map.entry(SaintScholarshipConnector.class, "saint"),
                Map.entry(LmsAssignmentsConnector.class, "lms"),
                Map.entry(LmsMaterialsConnector.class, "lms"),
                Map.entry(LibrarySeatConnector.class, "library"),
                Map.entry(LibraryBookConnector.class, "library"),
                Map.entry(LibraryLoansConnector.class, "library"),
                Map.entry(LibraryReservationConnector.class, "library"),
                Map.entry(DormMealConnector.class, "dorm"),
                Map.entry(MealConnector.class, "meal"),
                Map.entry(NoticeConnector.class, "notice"),
                Map.entry(DepartmentNoticeConnector.class, "notice"),
                Map.entry(AcademicCalendarConnector.class, "calendar"),
                Map.entry(AcademicPolicyConnector.class, "policy"));

        expected.forEach((type, system) -> {
            assertThat(ConnectorMetricsPostProcessor.isConnectorInterface(type)).as(type.getSimpleName()).isTrue();
            assertThat(ConnectorMetricsPostProcessor.system(type)).as(type.getSimpleName()).isEqualTo(system);
        });
    }

    @Test
    void proxyReturnsTheConnectorResultAndRecordsOk() {
        MealConnector target = mock(MealConnector.class);
        MealResponse response = mock(MealResponse.class);
        when(target.fetchMeal(any(), any())).thenReturn(response);

        MealConnector proxy = (MealConnector) postProcessor.postProcessAfterInitialization(target, "meal");

        assertThat(AopUtils.isAopProxy(proxy)).isTrue();
        assertThat(proxy.fetchMeal(LocalDate.of(2026, 12, 2), null)).isSameAs(response);
        assertThat(registry.get("connector.calls").tags("system", "meal", "operation", "fetchMeal")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get("connector.results")
                .tags("system", "meal", "operation", "fetchMeal", "outcome", "ok")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void proxyRethrowsTheSameExceptionAndRecordsItsOutcome() {
        MealConnector target = mock(MealConnector.class);
        ConnectorAccessBlockedException blocked = new ConnectorAccessBlockedException();
        when(target.fetchMeal(any(), any())).thenThrow(blocked);

        MealConnector proxy = (MealConnector) postProcessor.postProcessAfterInitialization(target, "meal");

        assertThatThrownBy(() -> proxy.fetchMeal(LocalDate.of(2026, 12, 2), null)).isSameAs(blocked);
        assertThat(registry.get("connector.calls").tags("system", "meal", "operation", "fetchMeal")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get("connector.results")
                .tags("system", "meal", "operation", "fetchMeal", "outcome", "blocked")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void leavesOtherBeansAndObjectMethodsAlone() {
        Object plain = List.of("a");
        assertThat(postProcessor.postProcessAfterInitialization(plain, "plain")).isSameAs(plain);

        MealConnector proxy = (MealConnector) postProcessor.postProcessAfterInitialization(
                mock(MealConnector.class), "meal");
        proxy.toString();
        proxy.hashCode();
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void metersCarryOnlyTheContractTags() {
        MealConnector target = mock(MealConnector.class);
        when(target.fetchMeal(any(), any())).thenThrow(new ConnectorTimeoutException());
        MealConnector proxy = (MealConnector) postProcessor.postProcessAfterInitialization(target, "meal");
        assertThatThrownBy(() -> proxy.fetchMeal(LocalDate.of(2026, 12, 2), null));

        registry.find("connector.calls").meters().forEach(meter -> assertThat(meter.getId().getTags())
                .extracting(tag -> tag.getKey()).containsExactlyInAnyOrder("system", "operation"));
        registry.find("connector.results").meters().forEach(meter -> {
            assertThat(meter.getId().getTags()).extracting(tag -> tag.getKey())
                    .containsExactlyInAnyOrder("system", "operation", "outcome");
            assertThat(ConnectorMetricsPostProcessor.SYSTEMS).contains(meter.getId().getTag("system"));
            assertThat(ConnectorMetricsPostProcessor.OUTCOMES).contains(meter.getId().getTag("outcome"));
        });
        assertThat(registry.find("connector.results").meters()).hasSize(1);
    }

    private static ConnectorMetricsPostProcessor postProcessor(MeterRegistry registry) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("meterRegistry", registry);
        return new ConnectorMetricsPostProcessor(beanFactory.getBeanProvider(MeterRegistry.class));
    }
}
