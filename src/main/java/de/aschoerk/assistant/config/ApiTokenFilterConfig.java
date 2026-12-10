package de.aschoerk.assistant.config;

import de.aschoerk.assistant.web.ApiTokenFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Maps {@link ApiTokenFilter} to {@code /api/*} only, so the static pages and
 * {@code GET /} stay reachable without a token.
 */
@Configuration
public class ApiTokenFilterConfig {

    @Bean
    public ApiTokenFilter apiTokenFilter(ApiTokenProvider provider) {
        return new ApiTokenFilter(provider);
    }

    @Bean
    public FilterRegistrationBean<ApiTokenFilter> apiTokenFilterRegistration(ApiTokenFilter filter) {
        FilterRegistrationBean<ApiTokenFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/*");
        registration.setOrder(1);
        return registration;
    }
}
