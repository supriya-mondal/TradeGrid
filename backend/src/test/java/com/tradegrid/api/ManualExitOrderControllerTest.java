package com.tradegrid.api;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.OrderBookSnapshot;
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
class ManualExitOrderControllerTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-manual-exit-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaperBrokerAdapter paperBrokerAdapter;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() {
        paperBrokerAdapter.clearPositions();
        Instant now = Instant.now();
        paperBrokerAdapter.publishDepth(new OrderBookSnapshot(
                100001L, "NIFTY26000CE",
                List.of(
                        new DepthLevel(new BigDecimal("128.45"), 650, 2),
                        new DepthLevel(new BigDecimal("128.40"), 1300, 3)
                ),
                List.of(
                        new DepthLevel(new BigDecimal("128.55"), 650, 2),
                        new DepthLevel(new BigDecimal("128.60"), 1300, 3)
                ),
                new BigDecimal("128.50"), now
        ));
    }

    @Test
    void returnsInstrumentDepthAndPlacesSlicedManualLimitExitOrder() throws Exception {
        HttpResponse<String> depthResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/depth?symbol=NIFTY26000CE"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(depthResp.statusCode()).isEqualTo(200);
        JsonNode depth = objectMapper.readTree(depthResp.body());
        assertThat(depth.path("tradingSymbol").asText()).isEqualTo("NIFTY26000CE");
        assertThat(depth.path("lotSize").asInt()).isEqualTo(65);
        assertThat(depth.path("maxLotsPerOrder").asInt()).isEqualTo(27);
        assertThat(new BigDecimal(depth.path("ltp").asText())).isEqualByComparingTo("128.50");
        assertThat(depth.path("bids").size()).isEqualTo(2);
        assertThat(depth.path("asks").size()).isEqualTo(2);

        // Place a resting 30-lot SELL exit @ 250.00 (above bestBid 128.45) -> slices into 27L (1755) + 3L (195)
        String body = """
                {
                  "tradingSymbol": "NIFTY26000CE",
                  "product": "NRML",
                  "side": "SELL",
                  "lots": 30,
                  "price": 250.03,
                  "tag": "MANUAL_EXIT"
                }
                """;
        HttpResponse<String> placeResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(placeResp.statusCode()).isEqualTo(200);
        JsonNode placed = objectMapper.readTree(placeResp.body());
        assertThat(placed.path("orderIds").size()).isEqualTo(2);
        assertThat(new BigDecimal(placed.path("price").asText())).isEqualByComparingTo("250.05");
        assertThat(placed.path("quantity").asInt()).isEqualTo(1950);

        HttpResponse<String> openResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/open"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(openResp.statusCode()).isEqualTo(200);
        JsonNode openArr = objectMapper.readTree(openResp.body());
        assertThat(openArr.size()).isEqualTo(2);
    }
}
