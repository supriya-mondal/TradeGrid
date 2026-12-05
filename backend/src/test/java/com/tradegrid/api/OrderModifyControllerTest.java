package com.tradegrid.api;

import com.tradegrid.broker.paper.PaperBrokerAdapter;
import com.tradegrid.domain.DepthLevel;
import com.tradegrid.domain.Exchange;
import com.tradegrid.domain.OrderBookSnapshot;
import com.tradegrid.domain.OrderRequest;
import com.tradegrid.domain.OrderSide;
import com.tradegrid.domain.OrderType;
import com.tradegrid.domain.ProductType;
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
class OrderModifyControllerTest {

    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-order-modify-", ".db");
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
    void listsOpenOrderWithDepthAndAllowsManualModifyAndFillAndCancel() throws Exception {
        // Place a resting SELL order @ 250.00 (above bestBid 128.45)
        String orderId = paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.SELL, OrderType.LIMIT, new BigDecimal("250.00"), 325, "MANUAL"
        ));

        HttpResponse<String> openResp = http.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/api/v1/orders/open")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(openResp.statusCode()).isEqualTo(200);
        JsonNode openArr = objectMapper.readTree(openResp.body());
        assertThat(openArr.size()).isEqualTo(1);
        JsonNode card = openArr.get(0);
        assertThat(card.path("orderId").asText()).isEqualTo(orderId);
        assertThat(card.path("source").asText()).isEqualTo("BROKER");
        assertThat(card.path("lots").asInt()).isEqualTo(5);
        assertThat(card.path("bids").size()).isEqualTo(2);
        assertThat(card.path("asks").size()).isEqualTo(2);
        assertThat(card.path("totalBidLots").asInt()).isEqualTo(30);
        assertThat(card.path("totalAskLots").asInt()).isEqualTo(30);
        assertThat(card.path("bestBid").decimalValue()).isEqualByComparingTo("128.45");

        // Invalid price -> 400
        HttpResponse<String> badResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + orderId))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"price\":0,\"lots\":5}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(badResp.statusCode()).isEqualTo(400);

        // Modify to 210.03 (rounds to 210.05) and 4 lots -> stays OPEN
        HttpResponse<String> modResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + orderId))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"price\":210.03,\"lots\":4}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(modResp.statusCode()).isEqualTo(200);
        JsonNode modJson = objectMapper.readTree(modResp.body());
        assertThat(modJson.path("price").decimalValue()).isEqualByComparingTo("210.05");
        assertThat(modJson.path("quantity").asInt()).isEqualTo(260);
        assertThat(modJson.path("status").asText()).isEqualTo("OPEN");

        // Modify to bestBid 128.45 -> fills immediately
        HttpResponse<String> fillResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + orderId))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"price\":128.45,\"lots\":4}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(fillResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(fillResp.body()).path("status").asText()).isEqualTo("COMPLETE");
        assertThat(paperBrokerAdapter.fetchOpenPositions()).hasSize(1);
        assertThat(paperBrokerAdapter.fetchOpenPositions().get(0).netQty()).isEqualTo(-260);

        // Place another resting BUY order @ 10.00 and cancel via DELETE
        String buyOrderId = paperBrokerAdapter.placeOrder(new OrderRequest(
                "NIFTY26000CE", Exchange.NFO, ProductType.NRML,
                OrderSide.BUY, OrderType.LIMIT, new BigDecimal("10.00"), 65, "MANUAL"
        ));
        HttpResponse<String> delResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + buyOrderId))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(delResp.statusCode()).isEqualTo(200);
        assertThat(paperBrokerAdapter.fetchOpenOrders()).isEmpty();

        // Seed a resting broker order via /api/v1/paper/orders and chase it via /api/v1/orders/{id}/chase
        HttpResponse<String> seedResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/paper/orders"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"tradingSymbol\":\"NIFTY26000CE\",\"product\":\"NRML\",\"side\":\"SELL\",\"lots\":2,\"limitPrice\":250.00}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(seedResp.statusCode()).isEqualTo(200);
        String seededOrderId = objectMapper.readTree(seedResp.body()).path("orderId").asText();

        HttpResponse<String> chaseResp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/orders/" + seededOrderId + "/chase"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(chaseResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(chaseResp.body()).path("mode").asText()).isEqualTo("DIRECT_CHASE");

        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline
                && paperBrokerAdapter.fetchOpenPositions().get(0).netQty() != -390) {
            Thread.sleep(30L);
        }
        assertThat(paperBrokerAdapter.fetchOpenOrders()).isEmpty();
        assertThat(paperBrokerAdapter.fetchOpenPositions().get(0).netQty()).isEqualTo(-390);
    }
}
