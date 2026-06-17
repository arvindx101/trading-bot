package com.stock.tradingbot.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides an {@link ObjectMapper} bean. Boot's Jackson auto-configuration only kicks in
 * when spring-web is present; this is a non-web app, so we define the mapper ourselves.
 * The {@code JavaTimeModule} lets us serialize {@code java.time} types in state files.
 */
@Configuration
public class JacksonConfig {

    @Bean
    public ObjectMapper objectMapper() {
        return JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .build();
    }
}
