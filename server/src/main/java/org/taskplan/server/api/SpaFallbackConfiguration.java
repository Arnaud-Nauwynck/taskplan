package org.taskplan.server.api;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Serves the UI bundle copied into {@code static/} at build time, with SPA fallback to {@code index.html}. Controller
 * mappings (API, actuator, MCP) take precedence over this handler, so only unmatched paths reach it.
 */
@Configuration(proxyBeanMethods = false)
class SpaFallbackConfiguration implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/")
                .resourceChain(true)
                .addResolver(new SpaFallbackResourceResolver());
    }
}
