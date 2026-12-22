package de.aschoerk.assistant.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Forwards the Angular UI's client-side routes to its built index page.
 *
 * <p>The Angular bundle is built into {@code static/angular} with
 * {@code <base href="/angular/">}. Asset requests ({@code /angular/main-*.js}) are
 * served by the static resource handler; only the router paths need a forward, so
 * the mappings are listed explicitly instead of using a wildcard that would swallow
 * the assets.</p>
 *
 * <p>{@code /} is not listed here: {@code IndexController} serves the same index page
 * there, because it has to inject the API token into it.</p>
 *
 * <p>{@code /angular/} (with the trailing slash) is listed on its own: since Spring
 * Framework 6 a mapping for {@code /angular} no longer matches the trailing-slash form,
 * and without the mapping a refresh on the chat page's URL was answered by the static
 * resource handler with a listing of the bundle directory instead of the page.</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/angular").setViewName("forward:/angular/index.html");
        registry.addViewController("/angular/").setViewName("forward:/angular/index.html");
        registry.addViewController("/angular/settings").setViewName("forward:/angular/index.html");
        registry.addViewController("/angular/llm-log").setViewName("forward:/angular/index.html");
        registry.addViewController("/angular/changes").setViewName("forward:/angular/index.html");
        registry.addViewController("/angular/shell-test").setViewName("forward:/angular/index.html");
    }
}
