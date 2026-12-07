package com.tradegrid.execution.exit;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.broker.paper.PaperScenario;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SafeExitAbortAndOrdersSyncTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-exit-abort-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
        registry.add("tradegrid.mtm.stale-threshold-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private SafeExitOrchestrator safeExitOrchestrator;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        safeExitOrchestrator.abortAndDismissIfRunning("test reset");
        paperBrokerAdapter.setScenario(null, PaperScenario.NORMAL);
        paperBrokerAdapter.setScenario("NIFTY26000CE", PaperScenario.NORMAL);
        paperBrokerAdapter.clearPositions();
    }

    private void seedThinShortPosition() {
        // Use ZERO_ASK so the short-exit BUY order stays OPEN/CHASING while we test abort/modify
        paperBrokerAdapter.setScenario("NIFTY26000CE", PaperScenario.ZERO_ASK);
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("120.00"), 500, 2)),
                List.of(),
                new BigDecimal("120.00"),
                Instant.now()
        ));
        paperBrokerAdapter.seedPosition("NIFTY26000CE", "NRML", 3, true, new BigDecimal("130.00"), BigDecimal.ZERO);
    }

    private void waitForOpenOrder() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            if (!paperBrokerAdapter.fetchOpenOrders().isEmpty()) {
                return;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for Safe Exit chaser to place an open order");
    }

    @Test
    void abortSafeExitTransitionsToCancelledAndCancelsWorkingOrder() throws Exception {
        seedThinShortPosition();

        HttpRequest startReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/exit/all"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> startRes = http.send(startReq, HttpResponse.BodyHandlers.ofString());
        assertThat(startRes.statusCode()).isEqualTo(200);

        waitForOpenOrder();

        HttpRequest abortReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/exit/abort"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> abortRes = http.send(abortReq, HttpResponse.BodyHandlers.ofString());
        assertThat(abortRes.statusCode()).isEqualTo(200);

        SafeExitRunSnapshot aborted = objectMapper.readValue(abortRes.body(), SafeExitRunSnapshot.class);
        assertThat(aborted.state()).isEqualTo(SafeExitState.CANCELLED);
        assertThat(paperBrokerAdapter.fetchOpenOrders()).isEmpty();
    }

    @Test
    void clearPaperHistoryAbortsAndDismissesActiveSafeExit() throws Exception {
        seedThinShortPosition();

        HttpRequest startReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/exit/all"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        http.send(startReq, HttpResponse.BodyHandlers.ofString());

        waitForOpenOrder();

        HttpRequest clearReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/paper/history"))
                .DELETE()
                .build();
        HttpResponse<String> clearRes = http.send(clearReq, HttpResponse.BodyHandlers.ofString());
        assertThat(clearRes.statusCode()).isEqualTo(200);

        HttpRequest latestReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/exit/latest"))
                .GET()
                .build();
        HttpResponse<String> latestRes = http.send(latestReq, HttpResponse.BodyHandlers.ofString());
        assertThat(latestRes.statusCode()).isEqualTo(204);
        assertThat(paperBrokerAdapter.fetchOpenOrders()).isEmpty();
    }

    @Test
    void manualOrderModifyDuringSafeExitUpdatesChaserLimitAndTagsSource() throws Exception {
        seedThinShortPosition();

        HttpRequest startReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/exit/all"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        http.send(startReq, HttpResponse.BodyHandlers.ofString());

        waitForOpenOrder();

        HttpRequest openOrdersReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/orders/open"))
                .GET()
                .build();
        HttpResponse<String> openOrdersRes = http.send(openOrdersReq, HttpResponse.BodyHandlers.ofString());
        assertThat(openOrdersRes.statusCode()).isEqualTo(200);

        JsonNode openOrders = objectMapper.readTree(openOrdersRes.body());
        assertThat(openOrders.size()).isEqualTo(1);
        assertThat(openOrders.get(0).get("source").asText()).isEqualTo("SAFE_EXIT");
        String orderId = openOrders.get(0).get("orderId").asText();

        HttpRequest modifyReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/orders/" + orderId))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"price\": 121.50, \"lots\": 3}"))
                .build();
        HttpResponse<String> modifyRes = http.send(modifyReq, HttpResponse.BodyHandlers.ofString());
        assertThat(modifyRes.statusCode()).isEqualTo(200);

        BigDecimal observedLimit = null;
        long deadline = System.currentTimeMillis() + 1500L;
        while (System.currentTimeMillis() < deadline) {
            SafeExitRunSnapshot latest = safeExitOrchestrator.getLatestRun();
            if (latest != null && !latest.activeChasers().isEmpty()) {
                observedLimit = latest.activeChasers().get(0).currentLimitPrice();
                if (observedLimit != null && observedLimit.compareTo(new BigDecimal("121.50")) == 0) {
                    break;
                }
            }
            Thread.sleep(25L);
        }
        assertThat(observedLimit).isEqualByComparingTo(new BigDecimal("121.50"));

        safeExitOrchestrator.abortAndDismissIfRunning("cleanup");
    }
}
