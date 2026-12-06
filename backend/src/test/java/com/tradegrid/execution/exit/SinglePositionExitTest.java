package com.tradegrid.execution.exit;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.risk.hedge.PositionExclusionService;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SinglePositionExitTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-single-exit-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private PositionExclusionService exclusionService;

    @Autowired
    private SafeExitOrchestrator safeExitOrchestrator;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        paperBrokerAdapter.clearPositions();
        exclusionService.setExclusion("NIFTY26000CE", false, false, List.of());
        exclusionService.setExclusion("NIFTY27000CE", false, false, List.of());
    }

    @Test
    void exitsOnlyTargetLegEvenIfExcludedWhileLeavingOtherLegOpen() throws Exception {
        paperBrokerAdapter.seedPosition("NIFTY26000CE", "NRML", 1, true, new BigDecimal("128.50"), BigDecimal.ZERO);
        paperBrokerAdapter.seedPosition("NIFTY27000CE", "NRML", 1, false, new BigDecimal("42.50"), BigDecimal.ZERO);
        exclusionService.setExclusion("NIFTY26000CE", true, null, paperBrokerAdapter.fetchOpenPositions());

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/position/NIFTY26000CE"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"GRACEFUL\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(200);

        awaitRunTerminal();
        assertThat(safeExitOrchestrator.getLatestRun().state()).isEqualTo(SafeExitState.COMPLETED);

        List<BrokerPosition> all = paperBrokerAdapter.fetchOpenPositions();
        BrokerPosition shortLeg = all.stream().filter(p -> "NIFTY26000CE".equals(p.tradingSymbol())).findFirst().orElseThrow();
        BrokerPosition longLeg = all.stream().filter(p -> "NIFTY27000CE".equals(p.tradingSymbol())).findFirst().orElseThrow();

        assertThat(shortLeg.netQty()).isZero();
        assertThat(longLeg.netQty()).isEqualTo(65);
    }

    @Test
    void haltsWithStuckShortWhenSingleShortLegIsRejected() throws Exception {
        paperBrokerAdapter.seedPosition("NIFTY26000CE", "NRML", 1, true, new BigDecimal("128.50"), BigDecimal.ZERO);
        paperBrokerAdapter.setForceReject("NIFTY26000CE", true);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/position/NIFTY26000CE"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"GRACEFUL\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(resp.body());
        assertThat(body.path("runId").asText()).startsWith("EXIT-");

        awaitRunTerminal();
        assertThat(safeExitOrchestrator.getLatestRun().state()).isEqualTo(SafeExitState.HALTED_STUCK_SHORT);
        assertThat(safeExitOrchestrator.getLatestRun().stuckShorts()).containsExactly("NIFTY26000CE");
    }

    @Test
    void dismissesCompletedRunAndClearsSnapshotAcrossReloads() throws Exception {
        paperBrokerAdapter.seedPosition("NIFTY26000CE", "NRML", 1, true, new BigDecimal("128.50"), BigDecimal.ZERO);

        HttpResponse<String> exitResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/position/NIFTY26000CE"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"GRACEFUL\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(exitResp.statusCode()).isEqualTo(200);
        awaitRunTerminal();
        String runId = safeExitOrchestrator.getLatestRun().runId();

        HttpResponse<String> latestBefore = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/latest"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(latestBefore.statusCode()).isEqualTo(200);

        HttpResponse<String> snapshotBefore = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/dashboard/snapshot"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(snapshotBefore.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(snapshotBefore.body()).path("safeExitRun").isNull()).isFalse();

        HttpResponse<String> wrongDismiss = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/latest?runId=EXIT-WRONG"))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(wrongDismiss.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(wrongDismiss.body()).path("dismissed").asBoolean()).isFalse();
        assertThat(safeExitOrchestrator.getLatestRun()).isNotNull();

        HttpResponse<String> dismissResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/latest?runId=" + runId))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(dismissResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(dismissResp.body()).path("dismissed").asBoolean()).isTrue();

        HttpResponse<String> latestAfter = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/exit/latest"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(latestAfter.statusCode()).isEqualTo(204);

        HttpResponse<String> snapshotAfter = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/dashboard/snapshot"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(snapshotAfter.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(snapshotAfter.body()).path("safeExitRun").isNull()).isTrue();
    }

    private void awaitRunTerminal() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            var run = safeExitOrchestrator.getLatestRun();
            if (run != null && (run.state() == SafeExitState.COMPLETED || run.state() == SafeExitState.HALTED_STUCK_SHORT)) {
                return;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError("Single position safe exit did not reach terminal state");
    }
}
