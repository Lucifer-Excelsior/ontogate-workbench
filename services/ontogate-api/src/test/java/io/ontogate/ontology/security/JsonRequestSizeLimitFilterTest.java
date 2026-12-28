// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class JsonRequestSizeLimitFilterTest {
    @Test
    void rejectsOversizedContentLengthBeforeInvokingChain() throws Exception {
        JsonRequestSizeLimitFilter filter = new JsonRequestSizeLimitFilter(64);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/projects");
        request.setContentType("application/json");
        request.setContent("x".repeat(65).getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("Chain must not be invoked when Content-Length exceeds limit");
        });

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"status\":413").contains("Payload Too Large");
    }

    @Test
    void abortsChunkedStreamAtBoundedServletInputStreamLimitWith413() throws Exception {
        JsonRequestSizeLimitFilter filter = new JsonRequestSizeLimitFilter(64);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/projects") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        request.setContentType("application/json");
        request.setContent("y".repeat(128).getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> req.getInputStream().readAllBytes());

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/problem+json");
    }

    @Test
    void allowsExactLimitPayloadMultipartAndSafeMethods() throws Exception {
        JsonRequestSizeLimitFilter filter = new JsonRequestSizeLimitFilter(64);

        MockHttpServletRequest exact = new MockHttpServletRequest("POST", "/api/v1/projects") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        exact.setContentType("application/json");
        exact.setContent("z".repeat(64).getBytes(StandardCharsets.UTF_8));
        AtomicBoolean exactRead = new AtomicBoolean();
        filter.doFilter(exact, new MockHttpServletResponse(), (req, res) -> {
            byte[] data = req.getInputStream().readAllBytes();
            assertThat(data).hasSize(64);
            exactRead.set(true);
        });
        assertThat(exactRead).isTrue();

        MockHttpServletRequest multipart = new MockHttpServletRequest("POST", "/api/v1/projects/p1/documents");
        multipart.setContentType("multipart/form-data; boundary=abc");
        multipart.setContent("m".repeat(256).getBytes(StandardCharsets.UTF_8));
        AtomicBoolean multipartPassed = new AtomicBoolean();
        filter.doFilter(multipart, new MockHttpServletResponse(), (req, res) -> multipartPassed.set(true));
        assertThat(multipartPassed).isTrue();

        MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/api/v1/projects");
        AtomicBoolean getPassed = new AtomicBoolean();
        filter.doFilter(getReq, new MockHttpServletResponse(), (req, res) -> getPassed.set(true));
        assertThat(getPassed).isTrue();
    }
}
