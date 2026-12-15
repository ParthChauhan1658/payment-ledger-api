package com.paymentledger.version;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Resolves the version of every {@code /v1} request before it is handled, so a malformed one is
 * refused before anything happens, and reports it back in the {@code Stripe-Version} response header.
 */
@Configuration
@EnableConfigurationProperties(ApiVersionProperties.class)
class VersionConfig implements WebMvcConfigurer {

    static final String VERSION_HEADER = "Stripe-Version";
    static final String CLIENT_HEADER = "Client-Id";

    private final VersionResolver resolver;

    VersionConfig(VersionResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                var version = resolver.resolve(
                        request.getHeader(VERSION_HEADER), request.getHeader(CLIENT_HEADER));
                response.setHeader(VERSION_HEADER, version.toString());
                return true;
            }
        }).addPathPatterns("/v1/**");
    }
}
