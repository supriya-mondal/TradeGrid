package com.tradegrid.api;

import com.tradegrid.audit.AuditService;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;
import com.tradegrid.execution.bucket.BucketBarrierMode;
import com.tradegrid.execution.bucket.BucketLegRequest;
import com.tradegrid.execution.bucket.CreateBucketRequest;
import com.tradegrid.persistence.AuditEventRepository;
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
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DashboardFeaturesTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-dash-features-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private AuditEventRepository auditEventRepository;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void dashboardIncludesIndicesAndClosedPositionsAndAuditClearAndSevenDayPurge() throws Exception {
        // Seed one open and one closed (0-lot) position in Paper Mode
        paperBrokerAdapter.clearPositions();
        paperBrokerAdapter.seedPosition("NIFTY26000CE", "NRML", 1, true, new BigDecimal("120.00"), BigDecimal.ZERO);
        paperBrokerAdapter.seedPosition("NIFTY27000CE", "NRML", 0, false, new BigDecimal("42.00"), new BigDecimal("1950.00"));
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("115.00"), 1000, 1)),
                List.of(new DepthLevel(new BigDecimal("116.00"), 1000, 1)),
                new BigDecimal("116.00"), Instant.now()
        ));

        HttpResponse<String> refreshResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/dashboard/refresh"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(refreshResp.statusCode()).isEqualTo(200);
        JsonNode dash = objectMapper.readTree(refreshResp.body());

        // Verify live indices include NIFTY 50, SENSEX, BANKNIFTY, INDIA VIX
        JsonNode indices = dash.path("indices");
        assertThat(indices.size()).isEqualTo(4);
        assertThat(indices.toString()).contains("NIFTY 50", "SENSEX", "BANKNIFTY", "INDIA VIX");

        // Verify open and closed positions are separated properly
        assertThat(dash.path("mtm").path("positions").size()).isEqualTo(1);
        assertThat(dash.path("mtm").path("positions").get(0).path("tradingSymbol").asText()).isEqualTo("NIFTY26000CE");
        assertThat(dash.path("mtm").path("closedPositions").size()).isEqualTo(1);
        assertThat(dash.path("mtm").path("closedPositions").get(0).path("tradingSymbol").asText()).isEqualTo("NIFTY27000CE");

        // Verify 7-day retention purge deletes >7d old rows while keeping recent rows
        Instant oldTs = Instant.now().minus(8, ChronoUnit.DAYS);
        auditEventRepository.insert(AuditSeverity.INFO, "OLD_TEST", "Expired 8d event", null, oldTs);
        auditService.log(AuditSeverity.INFO, "FRESH_TEST", "Fresh event");
        auditService.purgeExpiredLogs();
        assertThat(auditService.recent(100))
                .noneMatch(e -> "OLD_TEST".equals(e.category()))
                .anyMatch(e -> "FRESH_TEST".equals(e.category()));

        // Verify DELETE /api/v1/dashboard/audit-events clears all logs
        HttpResponse<String> clearResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/dashboard/audit-events"))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(clearResp.statusCode()).isEqualTo(200);
        assertThat(auditService.recent(50)).isEmpty();

        // Verify GET /api/v1/instruments/quotes and GET /api/v1/paper/state
        HttpResponse<String> quotesResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/instruments/quotes?symbols=NIFTY27000CE,NIFTY26000CE"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(quotesResp.statusCode()).isEqualTo(200);
        JsonNode quotesArr = objectMapper.readTree(quotesResp.body());
        assertThat(quotesArr.size()).isEqualTo(2);
        assertThat(quotesArr.get(0).path("ltp").asDouble()).isGreaterThan(0.0);

        HttpResponse<String> paperStateResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/paper/state"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(paperStateResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(paperStateResp.body()).path("scenario").asText()).isEqualTo("NORMAL");
    }

    @Test
    void removesIndividualAndFinishedBuckets() throws Exception {
        paperBrokerAdapter.clearPositions();
        CreateBucketRequest req = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("43.00"), false))
        );
        HttpResponse<String> createResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/buckets"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(req)))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(createResp.statusCode()).isEqualTo(200);
        String bucketId = objectMapper.readTree(createResp.body()).path("bucketId").asText();

        // Wait until COMPLETED
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> listResp = http.send(
                    HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/api/v1/buckets")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            JsonNode arr = objectMapper.readTree(listResp.body());
            if (arr.size() > 0 && "COMPLETED".equals(arr.get(0).path("status").asText())) {
                break;
            }
            Thread.sleep(30L);
        }

        // Remove individual completed bucket
        HttpResponse<String> delResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/buckets/" + bucketId))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(delResp.statusCode()).isEqualTo(200);

        HttpResponse<String> afterDel = http.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/api/v1/buckets")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(objectMapper.readTree(afterDel.body()).size()).isZero();

        // Verify DELETE /api/v1/paper/history clears temporary paper positions & orders
        assertThat(paperBrokerAdapter.fetchOpenPositions()).isNotEmpty();
        HttpResponse<String> clearHistoryResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/paper/history"))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(clearHistoryResp.statusCode()).isEqualTo(200);
        assertThat(paperBrokerAdapter.fetchOpenPositions()).isEmpty();
    }
}
