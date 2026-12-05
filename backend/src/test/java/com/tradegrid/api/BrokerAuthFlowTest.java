package com.tradegrid.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BrokerAuthFlowTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-auth-test-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.kite.api-key", () -> "test_api_key_123");
        registry.add("tradegrid.kite.api-secret", () -> "test_api_secret_456");
        registry.add("tradegrid.kite.frontend-redirect-url", () -> "http://localhost:5173");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void returnsKiteLoginUrlAndRedirectsCallbackErrorsToFrontend() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        HttpResponse<String> loginResp = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/broker/auth/kite/login-url"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(loginResp.statusCode()).isEqualTo(200);
        JsonNode loginJson = objectMapper.readTree(loginResp.body());
        assertThat(loginJson.path("configured").asBoolean()).isTrue();
        assertThat(loginJson.path("loginUrl").asText())
                .contains("https://kite.trade/connect/login")
                .contains("api_key=test_api_key_123")
                .contains("v=3");

        HttpResponse<String> callbackResp = client.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/broker/auth/kite/callback?status=cancelled"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(callbackResp.statusCode()).isEqualTo(302);
        assertThat(callbackResp.headers().firstValue("Location").orElse(""))
                .startsWith("http://localhost:5173")
                .contains("kite_auth=error");
    }
}
