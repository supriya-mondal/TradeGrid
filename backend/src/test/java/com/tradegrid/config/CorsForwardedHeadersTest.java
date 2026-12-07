package com.tradegrid.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tradegrid.kite.frontend-redirect-url=https://tradegrid.supriyoslab.com"
        }
)
class CorsForwardedHeadersTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-cors-test-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
    }

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void postBehindHttpsTunnelWithForwardedHeadersIsAllowed() throws Exception {
        String body = """
                {
                  "sequential": false,
                  "barrierMode": "BUCKET_BARRIER",
                  "legs": [
                    {
                      "tradingSymbol": "NIFTY26000CE",
                      "product": "NRML",
                      "side": "BUY",
                      "lots": 1,
                      "desiredLimitPrice": 120.00,
                      "useChaser": false
                    }
                  ]
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/buckets/preview"))
                .header("Content-Type", "application/json")
                .header("Origin", "https://tradegrid.supriyoslab.com")
                .header("X-Forwarded-Host", "tradegrid.supriyoslab.com")
                .header("X-Forwarded-Proto", "https")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isBetween(200, 299);
    }

    @Test
    void optionsPreflightAllowsConfiguredFrontendOrigin() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/buckets"))
                .header("Origin", "https://tradegrid.supriyoslab.com")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin"))
                .contains("https://tradegrid.supriyoslab.com");
    }
}
