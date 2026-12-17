package com.ssuai.global.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers {@link RequestBodyLimitFilter} on every path. Ordered right after the access-log filter
 * (HIGHEST_PRECEDENCE + 10, so refusals are still access-logged) and before JwtAuthFilter (+100),
 * CsrfOriginGuardFilter (+110), RateLimitFilter (+120) and the Spring Security chain, so no body
 * has been touched yet. No endpoint takes an upload (no multipart), so nothing is exempt.
 */
@Configuration
class RequestBodyLimitFilterConfig {

    @Bean
    FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilterRegistration(
            @Value("${ssuai.security.max-request-body-bytes:1048576}") long maxRequestBodyBytes,
            ObjectMapper objectMapper) {
        FilterRegistrationBean<RequestBodyLimitFilter> registration =
                new FilterRegistrationBean<>(new RequestBodyLimitFilter(maxRequestBodyBytes, objectMapper));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        return registration;
    }
}
