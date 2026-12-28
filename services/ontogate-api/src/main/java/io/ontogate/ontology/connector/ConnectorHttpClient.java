// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.ontogate.ontology.security.AccessDeniedException;

/** Shared SSRF, redirect and response-size boundary for connector HTTP reads. */
@Service
public class ConnectorHttpClient {
    private final boolean allowPrivateNetwork;
    private final int maximumResponseBytes;
    private final String deploymentMode;
    private final java.util.concurrent.ExecutorService executor;
    private final HttpClient client;

    @Autowired
    public ConnectorHttpClient(
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.connectors.maximum-document-bytes:1048576}") int maximumResponseBytes,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.allowPrivateNetwork = allowPrivateNetwork;
        this.maximumResponseBytes = maximumResponseBytes;
        this.deploymentMode = deploymentMode == null ? "LOCAL" : deploymentMode.trim().toUpperCase(Locale.ROOT);
        this.executor = allowPrivateNetwork ? null : NetworkAddressGuard.newPublicOnlyHttpExecutor("connector-http");
        HttpClient.Builder builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER);
        if (this.executor != null) builder.executor(this.executor);
        this.client = builder.build();
    }

    public ConnectorHttpClient(boolean allowPrivateNetwork, int maximumResponseBytes) {
        this(allowPrivateNetwork, maximumResponseBytes, "LOCAL");
    }

    @PreDestroy
    public void close() {
        client.close();
        if (executor != null) executor.shutdownNow();
    }

    public boolean isAllowPrivateNetwork() {
        return allowPrivateNetwork;
    }

    public ConnectorHttpResponse get(String endpoint, int timeoutSeconds, Map<String, String> headers) {
        return get(endpoint, timeoutSeconds, headers, maximumResponseBytes);
    }

    public ConnectorHttpResponse get(String endpoint, int timeoutSeconds, Map<String, String> headers, int responseByteLimit) {
        return request("GET", endpoint, timeoutSeconds, headers, null, new byte[0], responseByteLimit);
    }

    public ConnectorHttpResponse post(String endpoint, int timeoutSeconds, Map<String, String> headers, String contentType, byte[] body) {
        return request("POST", endpoint, timeoutSeconds, headers, contentType, body == null ? new byte[0] : body, maximumResponseBytes);
    }

    /** Execute a fixed, governed HTTP command. Redirect, SSRF and response-size rules remain shared with connector reads. */
    public ConnectorHttpResponse command(String method, String endpoint, int timeoutSeconds, Map<String, String> headers, String contentType, byte[] body) {
        String normalized = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("POST", "PUT", "PATCH", "DELETE").contains(normalized)) {
            throw new AccessDeniedException(422, "Controlled HTTP commands support POST, PUT, PATCH or DELETE only");
        }
        return request(normalized, endpoint, timeoutSeconds, headers, contentType, body == null ? new byte[0] : body, maximumResponseBytes);
    }

    private ConnectorHttpResponse request(String method, String endpoint, int timeoutSeconds, Map<String, String> headers, String contentType, byte[] body, int byteLimit) {
        try {
            URI uri = URI.create(endpoint == null ? "" : endpoint.trim());
            boolean hasCredentialHeader = headers != null && headers.keySet().stream().anyMatch(
                name -> "Authorization".equalsIgnoreCase(name) || "X-API-Key".equalsIgnoreCase(name)
            );
            verify(uri, hasCredentialHeader);
            HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(Math.max(1, Math.min(timeoutSeconds, 30))));
            if ("GET".equals(method)) request.GET();
            else if ("POST".equals(method)) request.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            else if (Set.of("PUT", "PATCH", "DELETE").contains(method)) request.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            else throw new AccessDeniedException(422, "Unsupported connector HTTP method");
            if (contentType != null && !contentType.isBlank()) request.header("Content-Type", contentType);
            if (headers != null) headers.forEach(request::header);
            int maxBytes = Math.max(1, byteLimit);
            HttpResponse<InputStream> response;
            try (var ignored = NetworkAddressGuard.enterPublicOnlyScope(!allowPrivateNetwork)) {
                response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            }
            try (InputStream input = response.body()) {
                byte[] responseBody = input.readNBytes(maxBytes + 1);
                if (responseBody.length > maxBytes) {
                    throw new AccessDeniedException(422, "Connector response exceeds the configured size limit");
                }
                return new ConnectorHttpResponse(response.statusCode(), responseBody);
            }
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            throw new AccessDeniedException(422, "Unable to read connector endpoint: " + safeMessage(error));
        }
    }

    private void verify(URI uri, boolean hasCredentialHeader) {
        boolean strictHttps = hasCredentialHeader && ("PRODUCTION".equals(deploymentMode) || !allowPrivateNetwork);
        NetworkAddressGuard.verifyHttpUri(uri, allowPrivateNetwork, strictHttps, "connector");
    }

    private static String safeMessage(Exception error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        return message.replaceAll("(?i)(password|secret|token|credential|authorization)\\s*[=:]\\s*[^,;\\s]+", "$1=[REDACTED]");
    }

    public record ConnectorHttpResponse(int statusCode, byte[] body) {
        public String bodyAsUtf8() {
            return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
