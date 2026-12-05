package com.tradegrid;

import com.tradegrid.api.PaperController;
import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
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
class PaperModeStreamTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-test-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.mtm.stale-threshold-ms", () -> "350");
        registry.add("tradegrid.mtm.watchdog-interval-ms", () -> "100");
        registry.add("tradegrid.stream.coalesce-interval-ms", () -> "50");
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void streamsRealMtmAndTransitionsToFeedStaleAfterSilence() throws Exception {
        BlockingQueue<JsonNode> receivedSnapshots = new LinkedBlockingQueue<>();
        StandardWebSocketClient client = new StandardWebSocketClient();
        WebSocketSession wsSession = client.execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                JsonNode root = objectMapper.readTree(message.getPayload());
                if ("MTM_SNAPSHOT".equals(root.path("type").asText())) {
                    receivedSnapshots.offer(root.path("payload"));
                }
            }
        }, "ws://localhost:" + port + "/ws/stream").get(5, TimeUnit.SECONDS);

        try {
            var seedReq = new PaperController.SeedPositionsRequest(
                    true,
                    List.of(
                            new PaperController.SeedPositionItem("NIFTY26000CE", "NRML", 27, true, new BigDecimal("110.00"), BigDecimal.ZERO),
                            new PaperController.SeedPositionItem("NIFTY27000CE", "NRML", 27, false, new BigDecimal("40.00"), new BigDecimal("1500.00"))
                    )
            );
            HttpClient httpClient = HttpClient.newHttpClient();
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/paper/positions"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(seedReq)))
                    .build();
            HttpResponse<String> seedResp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            assertThat(seedResp.statusCode()).isBetween(200, 299);

            Instant now = Instant.now();
            paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                    100001L,
                    "NIFTY26000CE",
                    List.of(new DepthLevel(new BigDecimal("99.50"), 2500, 3)),
                    List.of(new DepthLevel(new BigDecimal("100.00"), 2500, 3)),
                    new BigDecimal("100.00"),
                    now
            ));
            paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                    100002L,
                    "NIFTY27000CE",
                    List.of(new DepthLevel(new BigDecimal("45.00"), 2500, 3)),
                    List.of(new DepthLevel(new BigDecimal("45.50"), 2500, 3)),
                    new BigDecimal("45.00"),
                    now
            ));

            // Short P&L: (110 - 100) * 1755 = +17550.00
            // Long P&L: (45 - 40) * 1755 = +8775.00
            // Total Real MTM = +26325.00, Realized = +1500.00
            JsonNode liveSnapshot = awaitMatchingSnapshot(receivedSnapshots, node ->
                    node.path("feedHealth").path("healthy").asBoolean(false)
                            && new BigDecimal(node.path("totalRealMtm").asText("0")).compareTo(new BigDecimal("26325.00")) == 0
            );
            assertThat(liveSnapshot).isNotNull();
            assertThat(new BigDecimal(liveSnapshot.path("totalRealizedPnl").asText())).isEqualByComparingTo("1500.00");

            // Wait past 350ms stale threshold with no synthetic ticks
            JsonNode staleSnapshot = awaitMatchingSnapshot(receivedSnapshots, node ->
                    "FEED_STALE".equals(node.path("feedHealth").path("status").asText())
            );
            assertThat(staleSnapshot).isNotNull();
            assertThat(staleSnapshot.path("feedHealth").path("staleSymbols").size()).isGreaterThanOrEqualTo(2);
        } finally {
            wsSession.close();
        }
    }

    private JsonNode awaitMatchingSnapshot(
            BlockingQueue<JsonNode> queue,
            java.util.function.Predicate<JsonNode> predicate
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode msg = queue.poll(250, TimeUnit.MILLISECONDS);
            if (msg != null && predicate.test(msg)) {
                return msg;
            }
        }
        return null;
    }
}
