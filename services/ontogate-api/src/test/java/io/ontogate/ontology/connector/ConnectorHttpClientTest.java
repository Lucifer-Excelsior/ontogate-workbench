// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import io.ontogate.ontology.security.AccessDeniedException;

class ConnectorHttpClientTest {
    @Test
    void rejectsLoopbackWhenPrivateTargetsAreDisabled() {
        ConnectorHttpClient client = new ConnectorHttpClient(false, 1024);
        assertThatThrownBy(() -> client.get("http://127.0.0.1:9/openapi.json", 1, Map.of()))
            .isInstanceOf(AccessDeniedException.class)
            .hasMessageContaining("Private-network connector targets are disabled");
    }

    @Test
    void doesNotFollowRedirectsEvenWhenPrivateFixturesAreEnabled() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/target", exchange -> {
            targetHits.incrementAndGet();
            byte[] body = "{}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ConnectorHttpClient client = new ConnectorHttpClient(true, 1024);
            var response = client.get("http://127.0.0.1:" + server.getAddress().getPort() + "/redirect", 2, Map.of());
            assertThat(response.statusCode()).isEqualTo(302);
            assertThat(targetHits).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesMaximumResponseBytes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/large", exchange -> {
            byte[] body = "0123456789".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ConnectorHttpClient client = new ConnectorHttpClient(true, 4);
            assertThatThrownBy(() -> client.get("http://127.0.0.1:" + server.getAddress().getPort() + "/large", 2, Map.of()))
                .isInstanceOf(AccessDeniedException.class).hasMessageContaining("size limit");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void postsBoundedSparqlBodiesWithoutFollowingRedirects() throws Exception {
        AtomicReference<String> observed = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/query", exchange -> {
            observed.set(exchange.getRequestMethod() + "|" + exchange.getRequestHeaders().getFirst("Content-Type") + "|" +
                new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] response = "{\"boolean\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/sparql-results+json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            ConnectorHttpClient client = new ConnectorHttpClient(true, 1024);
            byte[] query = "ASK { ?s ?p ?o }".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var response = client.post("http://127.0.0.1:" + server.getAddress().getPort() + "/query", 2,
                Map.of("Accept", "application/sparql-results+json"), "application/sparql-query; charset=UTF-8", query);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.bodyAsUtf8()).contains("true");
            assertThat(observed.get()).isEqualTo("POST|application/sparql-query; charset=UTF-8|ASK { ?s ?p ?o }");
        } finally {
            server.stop(0);
        }
    }
}
