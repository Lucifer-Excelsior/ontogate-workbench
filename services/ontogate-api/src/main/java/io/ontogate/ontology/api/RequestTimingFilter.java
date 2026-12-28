// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestTimingFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestTimingFilter.class);
    private static final long SLOW_REQUEST_MS = 500;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        applySecurityHeaders(response);
        long started = System.nanoTime();
        try {
            if (containsNullByteInRequest(request)) {
                response.setStatus(422);
                response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write(
                    "{\"type\":\"about:blank\",\"status\":422,\"title\":\"Unprocessable Entity\","
                        + "\"detail\":\"Request URI or query parameters must not contain NUL (\\\\u0000) bytes\","
                        + "\"timestamp\":\"" + Instant.now() + "\"}"
                );
                return;
            }
            chain.doFilter(request, response);
        } finally {
            long duration = Math.max(0, (System.nanoTime() - started) / 1_000_000);
            if (duration >= SLOW_REQUEST_MS) {
                log.warn("slow_request method={} path={} status={} durationMs={}",
                    request.getMethod(), request.getRequestURI(), response.getStatus(), duration);
            }
        }
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
        response.setHeader("Permissions-Policy", "camera=(), geolocation=(), microphone=()");
        response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
        if (!response.containsHeader("Cache-Control")) {
            response.setHeader("Cache-Control", "no-store");
        }
    }

    private static boolean containsNullByteInRequest(HttpServletRequest request) {
        if (hasRawOrPercentEncodedNullByte(request.getRequestURI())
            || hasRawOrPercentEncodedNullByte(request.getQueryString())) {
            return true;
        }
        Map<String, String[]> params = request.getParameterMap();
        if (params != null) {
            for (Map.Entry<String, String[]> entry : params.entrySet()) {
                if (hasLiteralNullByte(entry.getKey())) {
                    return true;
                }
                String[] values = entry.getValue();
                if (values != null) {
                    for (String val : values) {
                        if (hasLiteralNullByte(val)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasLiteralNullByte(String value) {
        return value != null && value.indexOf('\0') >= 0;
    }

    private static boolean hasRawOrPercentEncodedNullByte(String value) {
        if (value == null) return false;
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == '\0') return true;
            if (c == '%' && i + 2 < len) {
                char h1 = value.charAt(i + 1);
                char h2 = value.charAt(i + 2);
                if (h1 == '0' && h2 == '0') return true;
                if (Character.digit(h1, 16) >= 0 && Character.digit(h2, 16) >= 0) {
                    i += 2;
                }
            }
        }
        return false;
    }
}
