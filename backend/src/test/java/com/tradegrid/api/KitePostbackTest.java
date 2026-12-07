package com.tradegrid.api;

import com.tradegrid.broker.kite.KiteBrokerAdapter;
import com.tradegrid.domain.BrokerOrder;
import com.tradegrid.domain.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KitePostbackTest {

    private static final String TEST_SECRET = "test-postback-secret";
    private static Path tempDbPath;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        tempDbPath = Files.createTempFile("tradegrid-kite-postback-", ".db");
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + tempDbPath.toAbsolutePath());
        registry.add("tradegrid.kite.api-secret", () -> TEST_SECRET);
        registry.add("tradegrid.paper.synthetic-tick-interval-ms", () -> "60000");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private KiteBrokerAdapter kiteBrokerAdapter;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void rejectsInvalidChecksumAndCachesTerminalOrderFromValidPostbackWithoutDowngrade() throws Exception {
        String orderId = "261207000123456";
        String orderTimestamp = "2026-12-07 10:15:30";
        String validChecksum = sha256Hex(orderId + orderTimestamp + TEST_SECRET);

        String badPayload = """
                {
                  "order_id": "%s",
                  "order_timestamp": "%s",
                  "status": "COMPLETE",
                  "exchange": "NFO",
                  "tradingsymbol": "NIFTY26000CE",
                  "product": "NRML",
                  "transaction_type": "BUY",
                  "price": 128.5,
                  "quantity": 65,
                  "filled_quantity": 65,
                  "checksum": "deadbeef"
                }
                """.formatted(orderId, orderTimestamp);

        HttpResponse<String> badResp = postPostback(badPayload);
        assertThat(badResp.statusCode()).isEqualTo(401);
        assertThat(kiteBrokerAdapter.fetchOrder(orderId)).isEmpty();

        String completePayload = """
                {
                  "order_id": "%s",
                  "order_timestamp": "%s",
                  "status": "COMPLETE",
                  "exchange": "NFO",
                  "tradingsymbol": "NIFTY26000CE",
                  "product": "NRML",
                  "transaction_type": "BUY",
                  "price": 0,
                  "average_price": 128.5,
                  "quantity": 65,
                  "filled_quantity": 65,
                  "checksum": "%s"
                }
                """.formatted(orderId, orderTimestamp, validChecksum);

        HttpResponse<String> okResp = postPostback(completePayload);
        assertThat(okResp.statusCode()).isEqualTo(200);

        Optional<BrokerOrder> cached = kiteBrokerAdapter.fetchOrder(orderId);
        assertThat(cached).isPresent();
        assertThat(cached.get().status()).isEqualTo(OrderStatus.COMPLETE);
        assertThat(cached.get().filledQty()).isEqualTo(65);
        assertThat(cached.get().price()).isEqualByComparingTo("128.5");

        // Out-of-order OPEN postback must not downgrade COMPLETE back to OPEN
        String staleOpenPayload = """
                {
                  "order_id": "%s",
                  "order_timestamp": "%s",
                  "status": "OPEN",
                  "exchange": "NFO",
                  "tradingsymbol": "NIFTY26000CE",
                  "product": "NRML",
                  "transaction_type": "BUY",
                  "price": 128.5,
                  "quantity": 65,
                  "filled_quantity": 0,
                  "checksum": "%s"
                }
                """.formatted(orderId, orderTimestamp, validChecksum);

        HttpResponse<String> openResp = postPostback(staleOpenPayload);
        assertThat(openResp.statusCode()).isEqualTo(200);
        assertThat(kiteBrokerAdapter.fetchOrder(orderId)).get().extracting(BrokerOrder::status)
                .isEqualTo(OrderStatus.COMPLETE);
    }

    @Test
    void acceptsRawJsonBodyWithTextPlainContentTypeAndCancelAlias() throws Exception {
        String orderId = "261207000999888";
        String orderTimestamp = "2026-12-07 10:20:00";
        String validChecksum = sha256Hex(orderId + orderTimestamp + TEST_SECRET);

        String cancelPayload = """
                {
                  "order_id": "%s",
                  "order_timestamp": "%s",
                  "status": "CANCEL",
                  "exchange": "NFO",
                  "tradingsymbol": "NIFTY26000CE",
                  "product": "NRML",
                  "transaction_type": "SELL",
                  "price": 130.0,
                  "quantity": 65,
                  "filled_quantity": 0,
                  "checksum": "%s"
                }
                """.formatted(orderId, orderTimestamp, validChecksum);

        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/broker/kite/postback"))
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(cancelPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(kiteBrokerAdapter.fetchOrder(orderId)).get().extracting(BrokerOrder::status)
                .isEqualTo(OrderStatus.CANCELLED);
    }

    private HttpResponse<String> postPostback(String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/broker/kite/postback"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    private static String sha256Hex(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
