package com.tradegrid.execution.bucket;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.ProductType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BucketCancelAndFastTickTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-bucket-cancel-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
        registry.add("tradegrid.stream.coalesce-interval-ms", () -> "50");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private EntryBucketOrchestrator bucketOrchestrator;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetState() {
        paperBrokerAdapter.clearPositions();
        for (EntryBucketSnapshot b : bucketOrchestrator.listBuckets()) {
            try {
                bucketOrchestrator.cancelBucket(b.bucketId());
            } catch (RuntimeException ignored) {
            }
            try {
                bucketOrchestrator.removeBucket(b.bucketId());
            } catch (RuntimeException ignored) {
            }
        }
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
    }

    @Test
    void cancellingAllOrdersFromOrdersPageAutoClearsEmptyBucket() throws Exception {
        CreateBucketRequest request = new CreateBucketRequest(
                false,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 2, new BigDecimal("10.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 2, new BigDecimal("250.00"), false)
                )
        );
        JsonNode created = postJson("/api/v1/buckets", request);
        String bucketId = created.path("bucketId").asText();

        JsonNode openOrders = awaitOpenOrdersCount(2);
        for (JsonNode ord : openOrders) {
            HttpResponse<String> delResp = http.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + ord.path("orderId").asText()))
                            .DELETE()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(delResp.statusCode()).isEqualTo(200);
        }

        awaitNoBuckets(bucketId);
        assertThat(getJson("/api/v1/orders/open").size()).isZero();
    }

    @Test
    void cancelBucketWithZeroFillsCancelsOpenOrdersAndClearsBucket() throws Exception {
        CreateBucketRequest request = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 2, new BigDecimal("10.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 2, new BigDecimal("250.00"), false)
                )
        );
        JsonNode created = postJson("/api/v1/buckets", request);
        String bucketId = created.path("bucketId").asText();

        awaitOpenOrdersCount(1);

        postJson("/api/v1/buckets/" + bucketId + "/cancel", null);
        awaitNoBuckets(bucketId);
        assertThat(getJson("/api/v1/orders/open").size()).isZero();
    }

    @Test
    void partialFillThenCancellingRestingOrderTransitionsBucketToCancelledAndAllowsRemoval() throws Exception {
        CreateBucketRequest request = new CreateBucketRequest(
                true,
                BucketBarrierMode.BUCKET_BARRIER,
                List.of(
                        new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 2, new BigDecimal("42.00"), false),
                        new BucketLegRequest("NIFTY26000CE", ProductType.NRML, OrderSide.SELL, 2, new BigDecimal("250.00"), false)
                )
        );
        JsonNode created = postJson("/api/v1/buckets", request);
        String bucketId = created.path("bucketId").asText();

        String restingSellId = awaitOpenOrderBySide("SELL").path("orderId").asText();

        HttpResponse<String> delResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + restingSellId))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(delResp.statusCode()).isEqualTo(200);

        JsonNode bucket = awaitBucketStatus(bucketId, "CANCELLED");
        assertThat(bucket.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(paperBrokerAdapter.fetchOpenPositions()).hasSize(1);

        HttpResponse<String> removeResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/buckets/" + bucketId))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(removeResp.statusCode()).isEqualTo(200);
        awaitNoBuckets(bucketId);
    }

    @Test
    void websocketStreamsDepthUpdatesAndOrdersChangedQuickly() throws Exception {
        BlockingQueue<String> frameTypes = new LinkedBlockingQueue<>();
        StandardWebSocketClient client = new StandardWebSocketClient();
        WebSocketSession wsSession = client.execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                JsonNode root = objectMapper.readTree(message.getPayload());
                frameTypes.offer(root.path("type").asText());
            }
        }, "ws://localhost:" + port + "/ws/stream").get(5, TimeUnit.SECONDS);

        try {
            paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                    100001L, "NIFTY26000CE",
                    List.of(new DepthLevel(new BigDecimal("128.60"), 5000, 5)),
                    List.of(new DepthLevel(new BigDecimal("129.10"), 5000, 5)),
                    new BigDecimal("128.80"), Instant.now()
            ));
            CreateBucketRequest request = new CreateBucketRequest(
                    false,
                    BucketBarrierMode.BUCKET_BARRIER,
                    List.of(new BucketLegRequest("NIFTY27000CE", ProductType.NRML, OrderSide.BUY, 1, new BigDecimal("10.00"), false))
            );
            postJson("/api/v1/buckets", request);

            boolean sawDepth = false;
            boolean sawOrdersChanged = false;
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline && (!sawDepth || !sawOrdersChanged)) {
                String type = frameTypes.poll(200, TimeUnit.MILLISECONDS);
                if ("DEPTH_UPDATES".equals(type)) {
                    sawDepth = true;
                } else if ("ORDERS_CHANGED".equals(type)) {
                    sawOrdersChanged = true;
                }
            }
            assertThat(sawDepth).isTrue();
            assertThat(sawOrdersChanged).isTrue();
        } finally {
            wsSession.close();
        }
    }

    private JsonNode postJson(String path, Object body) throws Exception {
        String payload = body != null ? objectMapper.writeValueAsString(body) : "";
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .POST(HttpRequest.BodyPublishers.ofString(payload));
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
        return objectMapper.readTree(resp.body());
    }

    private JsonNode getJson(String path) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(200);
        return objectMapper.readTree(resp.body());
    }

    private JsonNode awaitOpenOrdersCount(int minCount) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode arr = getJson("/api/v1/orders/open");
            if (arr.size() >= minCount) {
                return arr;
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("Timed out waiting for at least " + minCount + " open orders");
    }

    private JsonNode awaitOpenOrderBySide(String side) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode arr = getJson("/api/v1/orders/open");
            for (JsonNode ord : arr) {
                if (side.equals(ord.path("side").asText())) {
                    return ord;
                }
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("Timed out waiting for open " + side + " order");
    }

    private void awaitNoBuckets(String bucketId) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode arr = getJson("/api/v1/buckets");
            boolean found = false;
            for (JsonNode b : arr) {
                if (bucketId.equals(b.path("bucketId").asText())) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return;
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("Timed out waiting for bucket " + bucketId + " to be cleared");
    }

    private JsonNode awaitBucketStatus(String bucketId, String expectedStatus) throws Exception {
        long deadline = System.currentTimeMillis() + 8000L;
        String lastBody = "";
        while (System.currentTimeMillis() < deadline) {
            JsonNode arr = getJson("/api/v1/buckets");
            lastBody = arr.toString();
            for (JsonNode b : arr) {
                if (bucketId.equals(b.path("bucketId").asText())
                        && expectedStatus.equals(b.path("status").asText())) {
                    return b;
                }
            }
            Thread.sleep(30L);
        }
        throw new AssertionError("Timed out waiting for bucket " + bucketId + " status " + expectedStatus + "; last buckets=" + lastBody);
    }
}
