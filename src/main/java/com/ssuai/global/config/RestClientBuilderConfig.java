package com.ssuai.global.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * The builder the library connectors and the LLM providers start their HTTP clients from. It
 * used to be declared inside the chat configuration, so the real library connectors could not
 * start with {@code ssuai.connector.chat=off} (ADR 0111).
 */
@Configuration(proxyBeanMethods = false)
class RestClientBuilderConfig {

    @Bean
    @ConditionalOnMissingBean
    RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }
}
