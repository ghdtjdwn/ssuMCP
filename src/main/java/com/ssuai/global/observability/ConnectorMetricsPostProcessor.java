package com.ssuai.global.observability;

import java.lang.reflect.Method;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import com.ssuai.domain.lms.connector.LmsUpstreamLimiter;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.LibraryAuthRequiredException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsAuthFailedException;
import com.ssuai.global.exception.LmsSessionExpiredException;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.exception.SaintSessionExpiredException;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Measures every call into a school-system connector: latency in the {@code connector.calls}
 * timer keyed by system and operation, and the outcome in the {@code connector.results} counter
 * (1 series per combination). Every bean that implements a {@code com.ssuai.domain..*Connector}
 * interface is wrapped in a Spring AOP JDK proxy over its interfaces: all connectors are injected
 * by interface, the exception thrown by the connector is rethrown unchanged, and the resilience
 * wiring inside the connector is not touched.
 *
 * <p>A JDK proxy turns a checked exception that the interface does not declare (a "sneaky throw")
 * into {@code UndeclaredThrowableException}. Connector methods must declare what they throw or
 * throw unchecked exceptions, as all of them do today.
 */
@Component
class ConnectorMetricsPostProcessor implements BeanPostProcessor {

    static final String METRIC = "connector.calls";
    static final String RESULTS = "connector.results";

    static final Set<String> SYSTEMS = Set.of(
            "saint", "lms", "library", "dorm", "meal", "notice", "calendar", "policy", "other");

    /**
     * ok = the school answered. local_reject = our own circuit breaker, rate limiter or bulkhead
     * refused the call, so it never reached the school.
     */
    static final Set<String> OUTCOMES = Set.of(
            "ok", "unavailable", "timeout", "rate_limited", "blocked", "parse",
            "auth_expired", "local_reject", "other");

    // com.ssuai.domain.<segment>... -> system label
    private static final Map<String, String> SYSTEM_BY_PACKAGE = Map.of(
            "saint", "saint",
            "lms", "lms",
            "library", "library",
            "dorm", "dorm",
            "meal", "meal",
            "notice", "notice",
            "campus", "calendar",
            "academic", "policy");
    private static final String DOMAIN_PACKAGE = "com.ssuai.domain.";

    private final ObjectProvider<MeterRegistry> registryProvider;

    // ObjectProvider: resolving the registry while post-processors are being created would build
    // it before Spring Boot configures it.
    ConnectorMetricsPostProcessor(ObjectProvider<MeterRegistry> registryProvider) {
        this.registryProvider = registryProvider;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        boolean connector = false;
        for (Class<?> type : ClassUtils.getAllInterfacesForClass(bean.getClass())) {
            connector |= isConnectorInterface(type);
        }
        if (!connector) {
            return bean;
        }
        ProxyFactory factory = new ProxyFactory(bean);
        factory.addAdvice((MethodInterceptor) invocation -> {
            Method method = invocation.getMethod();
            if (!isConnectorInterface(method.getDeclaringClass())) {
                return invocation.proceed();
            }
            long start = System.nanoTime();
            String outcome = "ok";
            try {
                return invocation.proceed();
            } catch (Throwable failure) {
                outcome = outcome(failure);
                throw failure;
            } finally {
                record(system(method.getDeclaringClass()), method.getName(), outcome, System.nanoTime() - start);
            }
        });
        return factory.getProxy(bean.getClass().getClassLoader());
    }

    private void record(String system, String operation, String outcome, long elapsedNanos) {
        try {
            MeterRegistry registry = registryProvider.getObject();
            Timer.builder(METRIC)
                    .description("School-system connector call latency by system and operation")
                    .tag("system", system)
                    .tag("operation", operation)
                    .register(registry)
                    .record(elapsedNanos, TimeUnit.NANOSECONDS);
            Counter.builder(RESULTS)
                    .description("School-system connector calls by system, operation and outcome")
                    .tag("system", system)
                    .tag("operation", operation)
                    .tag("outcome", outcome)
                    .register(registry)
                    .increment();
        } catch (RuntimeException ignored) {
            // Metrics must never change the connector's result.
        }
    }

    static boolean isConnectorInterface(Class<?> type) {
        return type.isInterface()
                && type.getName().startsWith(DOMAIN_PACKAGE)
                && type.getSimpleName().endsWith("Connector");
    }

    static String system(Class<?> connectorInterface) {
        String rest = connectorInterface.getName().substring(DOMAIN_PACKAGE.length());
        return SYSTEM_BY_PACKAGE.getOrDefault(rest.substring(0, rest.indexOf('.')), "other");
    }

    static String outcome(Throwable failure) {
        if (failure instanceof LmsUpstreamLimiter.LmsUpstreamThrottledException) {
            return "local_reject"; // our own LMS limiter (ADR 0105), not the school answering 429
        }
        if (failure instanceof ConnectorException connector) {
            return switch (connector.getErrorCode()) {
                case CONNECTOR_TIMEOUT -> "timeout";
                case CONNECTOR_UNAVAILABLE -> "unavailable";
                case SOURCE_ACCESS_BLOCKED -> "blocked";
                case UPSTREAM_RATE_LIMITED -> "rate_limited";
                case CONNECTOR_PARSE_ERROR -> "parse";
                case CIRCUIT_OPEN -> "local_reject";
                default -> "other";
            };
        }
        if (failure instanceof LmsApiException lms) {
            int status = lms.getStatusCode();
            if (status == 429) {
                return "rate_limited";
            }
            if (status == 408 || status == 504) {
                return "timeout";
            }
            return status == 425 || status >= 500 ? "unavailable" : "other";
        }
        if (failure instanceof LmsSessionExpiredException
                || failure instanceof SaintSessionExpiredException
                || failure instanceof LibraryAuthRequiredException
                || failure instanceof LmsAuthFailedException
                || failure instanceof SaintAuthFailedException) {
            return "auth_expired";
        }
        if (failure instanceof SaintPortalUnavailableException) {
            return "unavailable";
        }
        if (failure instanceof SocketTimeoutException || failure instanceof HttpTimeoutException) {
            return "timeout";
        }
        if (failure instanceof CallNotPermittedException
                || failure instanceof RequestNotPermitted
                || failure instanceof BulkheadFullException) {
            return "local_reject";
        }
        // The school answered: the seat was taken or is not reservable.
        if (failure instanceof LibrarySeatNotAvailableException) {
            return "ok";
        }
        return "other";
    }
}
