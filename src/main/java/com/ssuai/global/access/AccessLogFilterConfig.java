package com.ssuai.global.access;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration
class AccessLogFilterConfig {

    @Bean
    FilterRegistrationBean<AccessLogFilter> accessLogFilterRegistration(AccessLog accessLog) {
        FilterRegistrationBean<AccessLogFilter> registration = new FilterRegistrationBean<>(new AccessLogFilter(accessLog));
        registration.addUrlPatterns("/api/*", "/mcp");
        // Outermost of the application filters: wraps the JWT filter (HIGHEST + 100), the trace
        // filter and Spring Security, so the final status and the request's identity are known.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
