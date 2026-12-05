package com.tradegrid.execution.exit;

import com.tradegrid.api.ExitController;
import com.tradegrid.api.PaperController;
import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.AuditEvent;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.execution.ChaserConfig;
import com.tradegrid.execution.ExitMode;
import com.tradegrid.execution.ExitSequenceMode;
import com.tradegrid.execution.LongStartMode;
import com.tradegrid.persistence.SafeExitRepository;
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
class SafeExitEndToEndPaperTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-exit-e2e-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private SafeExitRepository safeExitRepository;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void executesAllShortsThenAllLongsOn30LotPosition() throws Exception {
        seed30LotStranglePair();

        var req = new ExitController.ExitAllRequest(ExitMode.GRACEFUL, ExitSequenceMode.ALL_SHORTS_THEN_ALL_LONGS, 5);
        JsonNode initial = postJson("/api/v1/exit/all", req);
        String runId = initial.path("runId").asText();
        assertThat(runId).startsWith("EXIT-");

        JsonNode completed = awaitExitTerminal(runId);
        assertThat(completed.path("state").asText()).isEqualTo("COMPLETED");
        assertThat(completed.path("shortsCompleted").asInt()).isEqualTo(1);
        assertThat(completed.path("longsCompleted").asInt()).isEqualTo(1);

        assertThat(paperBrokerAdapter.fetchOpenPositions())
                .allSatisfy(p -> assertThat(p.netQty()).isZero());

        List<SafeExitRepository.ExecutionOrderRow> orders = safeExitRepository.findOrdersByRunId(runId);
        // 30L * 65 = 1950 qty -> sliced at max 27L (1755 qty <= 1800 freeze) + 3L (195 qty)
        assertThat(orders).hasSize(4);
        assertThat(orders.get(0).side()).isEqualTo("BUY");
        assertThat(orders.get(0).quantity()).isEqualTo(1755);
        assertThat(orders.get(1).side()).isEqualTo("BUY");
        assertThat(orders.get(1).quantity()).isEqualTo(195);
        assertThat(orders.get(2).side()).isEqualTo("SELL");
        assertThat(orders.get(2).quantity()).isEqualTo(1755);
        assertThat(orders.get(3).side()).isEqualTo("SELL");
        assertThat(orders.get(3).quantity()).isEqualTo(195);

        assertThat(safeExitRepository.findRunStateById(runId)).contains("COMPLETED");
        List<AuditEvent> recent = auditService.recent(30);
        assertThat(recent).anyMatch(e -> "SAFE_EXIT".equals(e.category()) && e.message().contains("Slippage:"));
    }

    @Test
    void executesInterleavedFiveLotBatchesOn30LotPosition() throws Exception {
        seed30LotStranglePair();

        var req = new ExitController.ExitAllRequest(ExitMode.GRACEFUL, ExitSequenceMode.INTERLEAVED_BATCHES, 5);
        JsonNode initial = postJson("/api/v1/exit/all", req);
        String runId = initial.path("runId").asText();

        JsonNode completed = awaitExitTerminal(runId);
        assertThat(completed.path("state").asText()).isEqualTo("COMPLETED");

        assertThat(paperBrokerAdapter.fetchOpenPositions())
                .allSatisfy(p -> assertThat(p.netQty()).isZero());

        List<SafeExitRepository.ExecutionOrderRow> orders = safeExitRepository.findOrdersByRunId(runId);
        // 30L * 65 = 1950 qty in 5-lot (325) batches => 6 batches of 325 x 2 legs = 12 orders
        assertThat(orders).hasSize(12);
        for (int b = 0; b < 6; b++) {
            assertThat(orders.get(b * 2).side()).isEqualTo("BUY");
            assertThat(orders.get(b * 2).quantity()).isEqualTo(325);
            assertThat(orders.get(b * 2 + 1).side()).isEqualTo("SELL");
            assertThat(orders.get(b * 2 + 1).quantity()).isEqualTo(325);
        }
    }

    @Test
    void persistsChaserSettingsViaRestApi() throws Exception {
        ChaserConfig updated = new ChaserConfig(
                3,
                400L,
                2500L,
                new BigDecimal("0.03"),
                new BigDecimal("2.50"),
                LongStartMode.MID_PRICE,
                1200L,
                1,
                18,
                new BigDecimal("0.05"),
                ExitSequenceMode.INTERLEAVED_BATCHES,
                6
        );

        HttpRequest putReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/settings/chaser"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(updated)))
                .build();
        HttpResponse<String> putResp = http.send(putReq, HttpResponse.BodyHandlers.ofString());
        assertThat(putResp.statusCode()).isEqualTo(200);

        HttpRequest getReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/settings/chaser"))
                .GET()
                .build();
        HttpResponse<String> getResp = http.send(getReq, HttpResponse.BodyHandlers.ofString());
        assertThat(getResp.statusCode()).isEqualTo(200);
        ChaserConfig loaded = objectMapper.readValue(getResp.body(), ChaserConfig.class);
        assertThat(loaded.shortBufferTicks()).isEqualTo(3);
        assertThat(loaded.longStartMode()).isEqualTo(LongStartMode.MID_PRICE);
        assertThat(loaded.defaultSequenceMode()).isEqualTo(ExitSequenceMode.INTERLEAVED_BATCHES);
        assertThat(loaded.defaultBatchLots()).isEqualTo(6);

        // Restore defaults for other tests
        HttpRequest restoreReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/settings/chaser"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(ChaserConfig.defaults())))
                .build();
        http.send(restoreReq, HttpResponse.BodyHandlers.ofString());
    }

    private void seed30LotStranglePair() throws Exception {
        var seedReq = new PaperController.SeedPositionsRequest(
                true,
                List.of(
                        new PaperController.SeedPositionItem("NIFTY26000CE", "NRML", 30, true, new BigDecimal("128.50"), BigDecimal.ZERO),
                        new PaperController.SeedPositionItem("NIFTY27000CE", "NRML", 30, false, new BigDecimal("42.00"), new BigDecimal("1250.00"))
                )
        );
        postJson("/api/v1/paper/positions", seedReq);

        Instant now = Instant.now();
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L,
                "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("119.50"), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal("120.00"), 5000, 5)),
                new BigDecimal("120.00"),
                now
        ));
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100002L,
                "NIFTY27000CE",
                List.of(new DepthLevel(new BigDecimal("45.00"), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal("45.50"), 5000, 5)),
                new BigDecimal("45.00"),
                now
        ));
    }

    private JsonNode postJson(String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return objectMapper.readTree(resp.body());
    }

    private JsonNode awaitExitTerminal(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/exit/latest"))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode node = objectMapper.readTree(resp.body());
                String state = node.path("state").asText();
                if (runId.equals(node.path("runId").asText())
                        && ("COMPLETED".equals(state) || "HALTED_STUCK_SHORT".equals(state))) {
                    return node;
                }
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for Safe Exit run " + runId + " to reach terminal state");
    }
}
