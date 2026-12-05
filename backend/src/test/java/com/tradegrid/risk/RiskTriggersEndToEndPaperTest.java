package com.tradegrid.risk;

import com.tradegrid.api.PaperController;
import com.tradegrid.api.RiskController;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.BrokerPosition;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.execution.SafeExitRunSnapshot;
import com.tradegrid.execution.SafeExitState;
import com.tradegrid.execution.exit.SafeExitOrchestrator;
import com.tradegrid.persistence.PositionExclusionRepository;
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
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RiskTriggersEndToEndPaperTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-risk-e2e-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
        registry.add("tradegrid.mtm.stale-threshold-ms", () -> "15000");
        registry.add("tradegrid.risk.eval-interval-ms", () -> "40");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private PositionExclusionRepository exclusionRepository;

    @Autowired
    private PositionExclusionService exclusionService;

    @Autowired
    private GlobalRiskEvaluator riskEvaluator;

    @Autowired
    private SafeExitOrchestrator safeExitOrchestrator;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetState() throws InterruptedException {
        awaitNoActiveExitRun();
        riskEvaluator.updatePolicy(GlobalRiskPolicy.defaults());
        exclusionRepository.deleteAll();
        exclusionService.loadFromPersistence();
        paperBrokerAdapter.clearPositions();
    }

    @Test
    void profitTargetTriggersSafeExitPreservingExcludedShortAndMatchingLongHedgeAndLatchesDisarmed() throws Exception {
        seedThreeLegPortfolio();
        publishFreshDepth("118.00", "41.00", "88.00");

        // Exclude Short 26000CE -> warning must flag matching Long hedge 27000CE
        JsonNode excludeResp = putJson("/api/v1/positions/NIFTY26000CE/exclude",
                new RiskController.ExcludePositionRequest(true, false));
        assertThat(excludeResp.path("exclusion").path("unexcludedMatchingLongHedges").toString())
                .contains("NIFTY27000CE");

        // Arm Global Profit Target at +5,000 with 200ms debounce
        GlobalRiskPolicy policy = new GlobalRiskPolicy(
                true, new BigDecimal("5000.00"),
                false, new BigDecimal("-15000.00"),
                false, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                200L, true, true, RiskPolicyState.ARMED, null, null
        );
        putJson("/api/v1/risk/policy", policy);

        // Push NIFTY25500PE price down to 50.00 -> MTM increases by (90 - 50) * 750 = +30,000 > +5,000
        publishFreshDepth("118.00", "41.00", "50.00");

        awaitTriggeredDisarmed();

        // Wait briefly for SafeExitOrchestrator virtual thread to finish
        awaitSymbolFlat("NIFTY25500PE");

        List<BrokerPosition> open = paperBrokerAdapter.fetchOpenPositions();
        assertThat(open).anySatisfy(p -> {
            assertThat(p.tradingSymbol()).isEqualTo("NIFTY26000CE");
            assertThat(p.netQty()).isEqualTo(-650);
        });
        assertThat(open).anySatisfy(p -> {
            assertThat(p.tradingSymbol()).isEqualTo("NIFTY27000CE");
            assertThat(p.netQty()).isEqualTo(650);
        });
        assertThat(open).anySatisfy(p -> {
            assertThat(p.tradingSymbol()).isEqualTo("NIFTY25500PE");
            assertThat(p.netQty()).isZero();
        });
    }

    @Test
    void lossLimitTriggersEmergencySafeExitAndAutoLockHedgeWorks() throws Exception {
        seedThreeLegPortfolio();
        publishFreshDepth("118.00", "41.00", "90.00");

        // Exclude Short 26000CE, then auto-lock matching Long hedge
        putJson("/api/v1/positions/NIFTY26000CE/exclude",
                new RiskController.ExcludePositionRequest(true, false));
        JsonNode lockResp = postJson("/api/v1/positions/NIFTY26000CE/auto-lock-hedge", "{}");
        assertThat(lockResp.path("lockedSymbols").toString()).contains("NIFTY27000CE");
        assertThat(lockResp.path("riskStatus").path("excludedSymbols").path("NIFTY27000CE").asBoolean()).isTrue();

        // Arm Global Loss Limit at -10,000 with 200ms debounce
        GlobalRiskPolicy policy = new GlobalRiskPolicy(
                false, new BigDecimal("30000.00"),
                true, new BigDecimal("-10000.00"),
                false, new BigDecimal("30000.00"), new BigDecimal("27500.00"),
                new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                null, null,
                200L, true, true, RiskPolicyState.ARMED, null, null
        );
        putJson("/api/v1/risk/policy", policy);

        // Push NIFTY25500PE price up to 120.00 -> MTM drops by (90 - 120) * 750 = -22,500 <= -10,000
        publishFreshDepth("118.00", "41.00", "120.00");

        JsonNode latched = awaitTriggeredDisarmed();
        assertThat(latched.path("policy").path("lastTriggerReason").asText()).contains("Loss Limit");
        awaitSymbolFlat("NIFTY25500PE");
    }

    private void seedThreeLegPortfolio() throws Exception {
        var seedReq = new PaperController.SeedPositionsRequest(
                true,
                List.of(
                        new PaperController.SeedPositionItem("NIFTY26000CE", "NRML", 10, true, new BigDecimal("120.00"), BigDecimal.ZERO),
                        new PaperController.SeedPositionItem("NIFTY27000CE", "NRML", 10, false, new BigDecimal("40.00"), BigDecimal.ZERO),
                        new PaperController.SeedPositionItem("NIFTY25500PE", "NRML", 10, true, new BigDecimal("90.00"), BigDecimal.ZERO)
                )
        );
        postJson("/api/v1/paper/positions", seedReq);
    }

    private void publishFreshDepth(String shortCeAsk, String longCeBid, String shortPeAsk) {
        Instant now = Instant.now();
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal(shortCeAsk).subtract(new BigDecimal("0.50")), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal(shortCeAsk), 5000, 5)),
                new BigDecimal(shortCeAsk), now
        ));
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100002L, "NIFTY27000CE",
                List.of(new DepthLevel(new BigDecimal(longCeBid), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal(longCeBid).add(new BigDecimal("0.50")), 5000, 5)),
                new BigDecimal(longCeBid), now
        ));
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100003L, "NIFTY25500PE",
                List.of(new DepthLevel(new BigDecimal(shortPeAsk).subtract(new BigDecimal("0.50")), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal(shortPeAsk), 5000, 5)),
                new BigDecimal(shortPeAsk), now
        ));
    }

    private JsonNode postJson(String path, Object body) throws Exception {
        String json = body instanceof String s ? s : objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return objectMapper.readTree(resp.body());
    }

    private JsonNode putJson(String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return objectMapper.readTree(resp.body());
    }

    private JsonNode awaitTriggeredDisarmed() throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/risk/policy"))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode node = objectMapper.readTree(resp.body());
                if ("TRIGGERED_DISARMED".equals(node.path("effectiveState").asText())) {
                    return node;
                }
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for TRIGGERED_DISARMED state");
    }

    private void awaitNoActiveExitRun() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            SafeExitRunSnapshot run = safeExitOrchestrator.getLatestRun();
            if (run == null
                    || run.state() == SafeExitState.IDLE
                    || run.state() == SafeExitState.COMPLETED
                    || run.state() == SafeExitState.HALTED_STUCK_SHORT) {
                return;
            }
            Thread.sleep(25L);
        }
    }

    private void awaitSymbolFlat(String symbol) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            boolean flat = paperBrokerAdapter.fetchOpenPositions().stream()
                    .filter(p -> symbol.equals(p.tradingSymbol()))
                    .allMatch(p -> p.netQty() == 0);
            if (flat) {
                return;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for " + symbol + " to close flat");
    }
}
