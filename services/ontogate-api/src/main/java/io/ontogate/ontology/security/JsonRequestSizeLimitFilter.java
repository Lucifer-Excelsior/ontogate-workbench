// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Streaming HTTP request body-size guard for non-multipart write requests.
 * Rejects oversized Content-Length upfront and wraps ServletInputStream to abort
 * chunked/unbounded bodies before Jackson buffers them into heap (HTTP 413).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class JsonRequestSizeLimitFilter extends OncePerRequestFilter {
    public static final long DEFAULT_MAX_BODY_BYTES = 16L * 1024 * 1024;
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");

    private final long maxBodyBytes;

    @Autowired
    public JsonRequestSizeLimitFilter(
        @Value("${ontology.platform.http.max-json-body-bytes:16777216}") long maxBodyBytes
    ) {
        this.maxBodyBytes = maxBodyBytes > 0 ? maxBodyBytes : DEFAULT_MAX_BODY_BYTES;
    }

    public JsonRequestSizeLimitFilter() {
        this(DEFAULT_MAX_BODY_BYTES);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String method = request.getMethod();
        if (method == null || !BODY_METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            return true;
        }
        String contentType = request.getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBodyBytes) {
            rejectTooLarge(response, "Request payload exceeds the maximum allowed size of " + maxBodyBytes + " bytes");
            return;
        }
        BoundedBodyRequestWrapper wrapped = new BoundedBodyRequestWrapper(request, maxBodyBytes);
        try {
            chain.doFilter(wrapped, response);
        } catch (PayloadTooLargeException error) {
            if (!response.isCommitted()) {
                rejectTooLarge(response, error.getMessage());
            }
        } catch (ServletException error) {
            PayloadTooLargeException cause = findPayloadTooLarge(error);
            if (cause != null && !response.isCommitted()) {
                rejectTooLarge(response, cause.getMessage());
                return;
            }
            throw error;
        }
    }

    public static PayloadTooLargeException findPayloadTooLarge(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof PayloadTooLargeException tooLarge) {
                return tooLarge;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private static void rejectTooLarge(HttpServletResponse response, String detail) throws IOException {
        String safeDetail = detail == null || detail.isBlank()
            ? "Request payload exceeds the maximum allowed size"
            : detail.replace("\\", "\\\\").replace("\"", "\\\"");
        response.setStatus(413);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
            "{\"type\":\"about:blank\",\"status\":413,\"title\":\"Payload Too Large\",\"detail\":\""
                + safeDetail + "\",\"timestamp\":\"" + Instant.now() + "\"}"
        );
    }

    private static final class BoundedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final long maxBytes;
        private ServletInputStream boundedStream;

        BoundedBodyRequestWrapper(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (boundedStream == null) {
                boundedStream = new BoundedServletInputStream(super.getInputStream(), maxBytes);
            }
            return boundedStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(
                getInputStream(),
                encoding == null || encoding.isBlank() ? StandardCharsets.UTF_8.name() : encoding
            ));
        }
    }

    private static final class BoundedServletInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private final long maxBytes;
        private long bytesRead;

        BoundedServletInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value != -1 && ++bytesRead > maxBytes) {
                throw new PayloadTooLargeException("Request payload exceeds the maximum allowed size of " + maxBytes + " bytes");
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            long remaining = maxBytes - bytesRead;
            if (remaining <= 0) {
                int extra = delegate.read();
                if (extra == -1) return -1;
                bytesRead++;
                throw new PayloadTooLargeException("Request payload exceeds the maximum allowed size of " + maxBytes + " bytes");
            }
            int toRead = remaining >= len ? len : (int) (remaining + 1);
            int count = delegate.read(b, off, toRead);
            if (count > 0) {
                bytesRead += count;
                if (bytesRead > maxBytes) {
                    throw new PayloadTooLargeException("Request payload exceeds the maximum allowed size of " + maxBytes + " bytes");
                }
            }
            return count;
        }

        @Override
        public int available() throws IOException {
            return delegate.available();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }
    }
}
