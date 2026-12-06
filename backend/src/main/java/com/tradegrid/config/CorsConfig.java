package com.tradegrid.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private final List<String> allowedOrigins;

    public CorsConfig(
            @Value("${tradegrid.cors.allowed-origins:http://localhost:5173,http://127.0.0.1:5173}") String allowedOriginsCsv,
            @Value("${tradegrid.kite.frontend-redirect-url:}") String frontendRedirectUrl) {
        Set<String> origins = new LinkedHashSet<>();
        if (allowedOriginsCsv != null) {
            for (String raw : allowedOriginsCsv.split(",")) {
                String trimmed = stripTrailingSlash(raw.trim());
                if (!trimmed.isEmpty()) {
                    origins.add(trimmed);
                }
            }
        }
        String redirectOrigin = extractOrigin(frontendRedirectUrl);
        if (!redirectOrigin.isEmpty()) {
            origins.add(redirectOrigin);
        }
        this.allowedOrigins = new ArrayList<>(origins);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS")
                .allowedHeaders("*");
    }

    private static String extractOrigin(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String trimmed = stripTrailingSlash(url.trim());
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() != null && uri.getHost() != null) {
                int port = uri.getPort();
                return port > 0
                        ? uri.getScheme() + "://" + uri.getHost() + ":" + port
                        : uri.getScheme() + "://" + uri.getHost();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to trimmed value below.
        }
        return trimmed;
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
