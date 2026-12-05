package com.tradegrid.execution.bucket;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;
import com.tradegrid.persistence.EntryBucketRepository;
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
class EntryBucketEndToEndPaperTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-bucket-e2e-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
        registry.add("tradegrid.mtm.stale-threshold-ms", () -> "15000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private EntryBucketRepository entryBucketRepository;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetPaper() {
        paperBrokerAdapter.clearPositions();
    }

    @Test
    void executesThirtyLotInterleavedSpreadAndLinksHedgesInPaperMode() throws Exception {
        Instant now = Instant.now();
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100002L, "NIFTY27000CE",
                List.of(new DepthLevel(new BigDecimal("41.50"), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal("42.00"), 5000, 5)),
                new BigDecimal("42.00"), now
        ));
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(new DepthLevel(new BigDecimal("128.50"), 5000, 5)),
                List.of(new DepthLevel(new BigDecimal("129.00"), 5000, 5)),
                new BigDecimal("128.50"), now
        ));

        CreateBucketRequest request = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 30, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 30, new BigDecimal("128.50"), false)
                )
        );

        JsonNode preview = postJson("/api/v1/buckets/preview", request);
        assertThat(preview.path("totalWaves").asInt()).isEqualTo(2);

        JsonNode submitted = postJson("/api/v1/buckets", request);
        String bucketId = submitted.path("bucketId").asText();
        assertThat(bucketId).startsWith("BKT-");

        JsonNode completed = awaitBucketCompleted(bucketId);
        assertThat(completed.path("waves").size()).isEqualTo(2);
        assertThat(completed.path("waves").get(0).path("status").asText()).isEqualTo("COMPLETED");
        assertThat(completed.path("waves").get(1).path("status").asText()).isEqualTo("COMPLETED");

        // Verify positions appear in dashboard snapshot with live Real MTM
        HttpRequest dashReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/dashboard/snapshot"))
                .GET()
                .build();
        HttpResponse<String> dashResp = http.send(dashReq, HttpResponse.BodyHandlers.ofString());
        assertThat(dashResp.statusCode()).isEqualTo(200);
        JsonNode dash = objectMapper.readTree(dashResp.body());
        JsonNode positions = dash.path("mtm").path("positions");
        assertThat(positions.size()).isEqualTo(2);

        // Verify explicit bucket_hedge_links recorded
        assertThat(entryBucketRepository.findLinkedLongSymbols("NIFTY26000CE"))
                .contains("NIFTY27000CE");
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

    private JsonNode awaitBucketCompleted(String bucketId) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/buckets"))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode list = objectMapper.readTree(resp.body());
                for (JsonNode b : list) {
                    if (bucketId.equals(b.path("bucketId").asText())
                            && "COMPLETED".equals(b.path("status").asText())) {
                        return b;
                    }
                }
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for bucket " + bucketId + " to complete");
    }
}
